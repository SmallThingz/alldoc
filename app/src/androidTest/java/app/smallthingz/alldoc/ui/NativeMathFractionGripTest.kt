package app.smallthingz.alldoc.ui

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Point
import android.graphics.Color
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.core.MarkdownDiagram
import app.smallthingz.alldoc.core.TexSource
import app.smallthingz.alldoc.state.TextPosition
import app.smallthingz.alldoc.theme.ThemeSettings
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.engine.MathSelectionStructure
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.PageTextScope
import app.smallthingz.alldoc.engine.TextBox
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

class NativeMathFractionGripTest {
    @Test fun measuredFractionActualGripsKeepStationaryAndReturnedAnchorsAndReleaseOnlyMovement() = exerciseGrips()

    @Test fun productionTexPairedGripsReachVisibleTargetsAndReturnWithoutChangingThePartialRange() = exercisePairedGrips(false)

    @Test fun productionTexPairedGripsKeepTheirInputSpaceInAnOffsetWindow() = exercisePairedGrips(true)

    private fun exercisePairedGrips(offsetWindow: Boolean) {
        MountedFraction(offsetWindow = offsetWindow, naturalRow = true).use { h -> h.ui {
            for (endpoint in NativeReaderSelectionHandle.entries) for (nearEdge in listOf(false, true)) {
                h.select()
                h.assertNaturalPair()
                val stationary = h.grab(endpoint, nearEdge)
                h.send(stationary, MotionEvent.ACTION_MOVE)
                h.send(stationary, MotionEvent.ACTION_UP)
                h.assertRange(2, 4, "y/2")

                h.select()
                val returning = h.grab(endpoint, nearEdge)
                // Sweep real, visible pointer positions; do not invert the production drag map.
                val reached = h.sweepToVisibleTarget(returning, endpoint)
                h.assertVisibleTarget(endpoint)
                h.send(returning, MotionEvent.ACTION_MOVE, returning.down)
                h.send(returning, MotionEvent.ACTION_UP, returning.down)
                h.assertRange(2, 4, "y/2")
                h.copyExpected("y/2")

                h.select()
                val release = h.grab(endpoint, nearEdge)
                assertEquals(returning.down.x, release.down.x, .001f)
                assertEquals(returning.down.y, release.down.y, .001f)
                // The same physical target must also work without any preceding MOVE.
                h.send(release, MotionEvent.ACTION_UP, reached)
                h.assertVisibleTarget(endpoint)
            }
        } }
    }

    @Test fun cancelledPairedDragCannotMoveOrFinishTheNextGesture() {
        MountedFraction(naturalRow = true).use { h -> h.ui {
            h.select()
            h.assertNaturalPair()
            val retired = h.grab(NativeReaderSelectionHandle.Start, nearEdge = true)
            val reached = h.sweepToVisibleTarget(retired, NativeReaderSelectionHandle.Start)
            h.send(retired, MotionEvent.ACTION_CANCEL, retired.down)
            h.assertRange(0, 4, "(x+y)/2")

            h.select()
            val current = h.grab(NativeReaderSelectionHandle.End, nearEdge = true)
            h.send(retired, MotionEvent.ACTION_MOVE, reached)
            h.send(retired, MotionEvent.ACTION_UP, reached)
            h.assertRange(2, 4, "y/2")
            h.sweepToVisibleTarget(current, NativeReaderSelectionHandle.End)
            h.assertVisibleTarget(NativeReaderSelectionHandle.End)
            h.send(current, MotionEvent.ACTION_MOVE, current.down)
            h.send(current, MotionEvent.ACTION_UP, current.down)
            h.assertRange(2, 4, "y/2")
        } }
    }

    private fun exerciseGrips() {
        MountedFraction().use { h -> h.ui {
            h.select()
            h.assertShifted()
            for (endpoint in NativeReaderSelectionHandle.entries) {
                h.select()
                val down = h.grab(endpoint)
                h.send(down, MotionEvent.ACTION_UP)
                h.assertRange(2, 4, "y/2")
                h.copyExpected("y/2")

                h.select()
                val returning = h.grab(endpoint)
                val target = if (endpoint == NativeReaderSelectionHandle.Start) h.atomEdge(0, false) else h.atomEdge(2, true)
                h.send(returning, MotionEvent.ACTION_MOVE, h.pointerAt(returning, target))
                if (endpoint == NativeReaderSelectionHandle.Start) h.assertRange(0, 4, "(x+y)/2") else h.assertRange(2, 3, "y")
                h.send(returning, MotionEvent.ACTION_MOVE, returning.down)
                h.send(returning, MotionEvent.ACTION_UP, returning.down)
                h.assertRange(2, 4, "y/2")
                h.copyExpected("y/2")

                h.select()
                val release = h.grab(endpoint)
                h.send(release, MotionEvent.ACTION_UP, h.pointerAt(release, target))
                if (endpoint == NativeReaderSelectionHandle.Start) h.assertRange(0, 4, "(x+y)/2") else h.assertRange(2, 3, "y")
            }
        } }
    }

    @Test fun fractionLeadingGripAlsoWorksWhenTrailingEndpointIsInFollowingText() {
        MountedFraction().use { h -> h.ui {
            h.select()
            h.extendToText()
            h.assertShifted()
            for (endpoint in NativeReaderSelectionHandle.entries) {
                h.select()
                h.extendToText()
                val gesture = h.grab(endpoint)
                h.send(gesture, MotionEvent.ACTION_UP)
                h.assertRange(2, 4, "y/2")
                h.copyExpected("y/2\nAfter")
            }
        } }
    }

    @Test fun nonzeroWindowOriginKeepsRootRelativeDockInTheCollisionSpace() {
        MountedFraction(offsetWindow = true).use { h -> h.ui {
            h.select()
            h.assertShifted()
            val visible = Rect()
            val origin = Point()
            assertTrue(h.list.getGlobalVisibleRect(visible, origin))
            val screen = IntArray(2).also(h.list::getLocationOnScreen)
            assertTrue("This fixture must exercise a window offset", screen[0] != origin.x || screen[1] != origin.y)
            val dock = Rect(visible.left, kotlin.math.floor(h.atomEdge(3, true).y).toInt() + origin.y,
                visible.right, visible.bottom)
            h.selection.visibleDockBounds = { it.set(dock); true }
            h.assertOriginal()
            h.assertRange(2, 4, "y/2")
            h.selection.visibleDockBounds = { false }
            h.assertShifted()
        } }
    }

    @Test fun insufficientViewportFallsBackWithoutChangingCanonicalSelection() {
        MountedFraction().use { h ->
            h.ui {
                h.select()
                h.assertShifted()
                val grip = h.artwork(NativeReaderSelectionHandle.Start)
                h.list.layoutParams = h.list.layoutParams.apply {
                    height = kotlin.math.floor(h.atomEdge(3, true).y + grip.height() - 1f).toInt()
                }
            }
            h.awaitLayout()
            h.ui { h.assertOriginal(); h.assertRange(2, 4, "y/2"); h.copyExpected("y/2") }
        }
    }

    @Test fun ordinaryTextKeepsItsOriginalGripAndStationaryCopy() {
        MountedFraction().use { h -> h.ui {
            val arguments = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, 3)
            }
            assertTrue(h.text.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, arguments))
            h.assertOriginal()
            for (endpoint in NativeReaderSelectionHandle.entries) {
                assertTrue(h.text.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, arguments))
                val gesture = h.grab(endpoint)
                h.send(gesture, MotionEvent.ACTION_MOVE)
                h.send(gesture, MotionEvent.ACTION_UP)
                h.copyExpected("Aft", h.text)
            }
        } }
    }

    private data class Grab(val time: Long, val down: PointF, val anchor: PointF)

    /** Real RecyclerView holder, controller placement and picking; no second grip probe. */
    private class MountedFraction(offsetWindow: Boolean = false, private val naturalRow: Boolean = false) : AutoCloseable {
        private val scenario = launchReaderTestActivity()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private var reader: NativeReaderTextView? = null
        private val raw = "\\frac{x+y}{2}"
        // Exact owned 307-byte TeX arrangement: production parsing, chunking and row measurement.
        private val source = if (!naturalRow) "$raw\nAfter" else """
            \documentclass{article}
            \usepackage{amsmath}
            \begin{document}
            The mean of two numbers.
            \begin{displaymath}
            \frac{x+y}{2}
            \end{displaymath}
            The same fraction in an unnumbered equation.
            \begin{equation*}
            \frac{x+y}{2}
            \end{equation*}
            The bracket form gives the same result.
            \[
            \frac{x+y}{2}
            \]
            \end{document}
        """.trimIndent() + "\n"
        private val markdown = if (naturalRow) requireNotNull(TexSource.document(source, false, true) { false }.markdown) else null
        private val prepared = NativeSelectionText(markdown?.plainText ?: source)
        // Measured atoms from the existing math-selection/fraction.json receipt, not uniform test boxes.
        private val atoms = listOf(
            TextBox(0, 1, .07707015f, .09349909f, .26015875f, .31487101f, false),
            TextBox(1, 2, .38337786f, .02459525f, .63376185f, .34956730f, false),
            TextBox(2, 3, .74657717f, .09349909f, .92474950f, .40967488f, false),
            TextBox(3, 4, .42480960f, .65010536f, .57481443f, .97556604f, false))
        private val fixturePage = PageText("x+y2", atoms, glyphs = atoms, scope = PageTextScope.RENDERED_LABELS,
            mathStructure = MathSelectionStructure.read(JSONArray().put(JSONObject().put("kind", "fraction")
                .put("start", 0).put("split", 3).put("end", 4)), JSONArray(), "x+y2", atoms))
        private val page: PageText get() = if (naturalRow) requireNotNull(image.labelPage) else fixturePage
        lateinit var list: RecyclerView
        lateinit var selection: NativeTextSelection
        lateinit var image: MarkdownLabelImage
        lateinit var text: TextView
        private var dialog: Dialog? = null
        private lateinit var clipboard: ClipboardManager
        private var originalClip: ClipData? = null
        private var copied = false
        private var lastDown = 0L
        private class Holder(view: View) : RecyclerView.ViewHolder(view)

        init {
            try {
                ui { activity ->
                    if (naturalRow) {
                        val native = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks(
                            onPosition = { _, _ -> }, onScrollEnd = {}, onLink = { _, _ -> }, onSearchResult = { _, _, _ -> }))
                        reader = native
                        list = native
                        selection = NativeReaderTextView::class.java.getDeclaredField("selection")
                            .apply { isAccessible = true }.get(native) as NativeTextSelection
                        native.bind(NativeReaderTextState(1L, source, markdown, false, TextPosition(),
                            Color.BLACK, Color.WHITE, "", true, ThemeSettings(ReadingMode.ORIGINAL)))
                    } else {
                        list = RecyclerView(activity).apply {
                            layoutManager = LinearLayoutManager(activity)
                            itemAnimator = null
                        }
                        selection = NativeTextSelection(list)
                        selection.updateSource(1L, source)
                        assertTrue(selection.installPreparedText(1L, prepared))
                        selection.updateDiagrams(listOf(MarkdownDiagram(0, raw.length, "math", raw)))
                        list.adapter = object : RecyclerView.Adapter<Holder>() {
                            override fun getItemCount() = 2
                            override fun getItemViewType(position: Int) = position
                            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
                                if (viewType == 0) {
                                    image = MarkdownLabelImage(activity).apply {
                                        scaleType = ImageView.ScaleType.CENTER
                                        setImageDrawable(GradientDrawable().apply {
                                            setSize(activity.readerDp(80), activity.readerDp(62))
                                            setColor(0xffeeeeee.toInt())
                                        })
                                        labelPage = page
                                    }
                                    return Holder(FrameLayout(activity).apply {
                                        layoutParams = RecyclerView.LayoutParams(-1, activity.readerDp(220))
                                        addView(image, FrameLayout.LayoutParams(-1, -1))
                                    })
                                }
                                text = TextView(activity).apply {
                                    text = "After"
                                    setPadding(activity.readerDp(24), activity.readerDp(8), 0, 0)
                                    layoutParams = RecyclerView.LayoutParams(-1, activity.readerDp(64))
                                }
                                return Holder(text)
                            }
                            override fun onBindViewHolder(holder: Holder, position: Int) {
                                if (position == 0) selection.bindImage(image, 0) else selection.bindRow(text, raw.length + 1, 5)
                            }
                        }
                    }
                    val host = FrameLayout(activity).apply { addView(list, FrameLayout.LayoutParams(-1, -1)) }
                    if (offsetWindow) {
                        dialog = Dialog(activity).apply {
                            setContentView(host)
                            val window = requireNotNull(window)
                            window.setBackgroundDrawableResource(android.R.color.transparent)
                            window.setGravity(Gravity.TOP or Gravity.LEFT)
                            show()
                            window.setLayout(activity.resources.displayMetrics.widthPixels - activity.readerDp(64),
                                activity.resources.displayMetrics.heightPixels - activity.readerDp(96))
                            window.attributes = window.attributes.apply { x = activity.readerDp(32); y = activity.readerDp(32) }
                        }
                    } else activity.setContentView(host)
                    clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    originalClip = clipboard.primaryClip
                }
                awaitLayout()
                if (naturalRow) {
                    ui {
                        assertEquals(307, source.toByteArray(Charsets.UTF_8).size)
                        assertTrue(selection.installPreparedText(1L, prepared))
                        if (image.labelPage == null) assertTrue(requireNotNull(image.requestRangeLabels).invoke())
                    }
                    val deadline = SystemClock.uptimeMillis() + 20_000
                    while (true) {
                        var ready = false
                        ui { ready = image.labelPage != null }
                        if (ready) break
                        check(SystemClock.uptimeMillis() < deadline) { "Production measured fraction labels did not arrive" }
                        SystemClock.sleep(16)
                    }
                    ui { assertEquals("x+y2", page.text); assertNotNull(page.mathStructure) }
                }
            } catch (failure: Throwable) {
                try { close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }
        fun ui(action: (ReaderTestActivity) -> Unit) = scenario.onActivity { it.verifyTestDisplay(); action(it) }
        fun awaitLayout() {
            val deadline = SystemClock.uptimeMillis() + 20_000
            while (true) {
                var ready = false
                ui {
                    if (naturalRow) for (index in 0 until list.childCount - 1) {
                        val row = list.getChildAt(index) as? NativeMarkdownDiagramRow ?: continue
                        val next = list.getChildAt(index + 1) as? TextView ?: continue
                        if (next.text.toString() != "The same fraction in an unnumbered equation.") continue
                        image = row.selectionImage
                        text = next
                        break
                    }
                    ready = ::image.isInitialized && ::text.isInitialized && list.hasWindowFocus() &&
                        !list.isLayoutRequested && !list.hasPendingAdapterUpdates() && image.width > 0 && text.layout != null &&
                        (!naturalRow || image.drawable != null && image.documentOwner === selection && !image.isLayoutRequested)
                }
                if (ready) return
                check(SystemClock.uptimeMillis() < deadline) { "Fraction fixture did not settle" }
                SystemClock.sleep(16)
            }
        }
        private fun update() = NativeTextSelection::class.java.getDeclaredMethod("updateHandles").apply { isAccessible = true }.invoke(selection)
        private fun field(name: String): Any = NativeTextSelection::class.java.getDeclaredField(name)
            .apply { isAccessible = true }.get(selection)!!
        private fun grips(): ReaderSelectionGrips { update(); return field("handles") as ReaderSelectionGrips }
        fun artwork(endpoint: NativeReaderSelectionHandle) = RectF().also { assertTrue(grips().copyCompleteArtworkBounds(endpoint, it)) }
        fun select() {
            val selected = requireNotNull(nativeSelectionPageSlice(0, page, PointF(), PointF(), PointF(1f, 1f), 2, 4))
            assertTrue(selection.startImageSelection(image, selected, false))
            assertRange(2, 4, "y/2")
        }
        fun assertRange(start: Int, end: Int, copy: String) {
            val selected = requireNotNull(image.documentRange)
            assertEquals(start, selected.startOffset); assertEquals(end, selected.endOffset); assertEquals(copy, selected.text)
        }
        fun assertShifted() {
            val displayed = artwork(NativeReaderSelectionHandle.Start)
            assertTrue(displayed.top > (field("startHandle") as PointF).y)
            assertTrue(displayed.top >= atomEdge(3, true).y)
            assertFalse(RectF.intersects(displayed, artwork(NativeReaderSelectionHandle.End)))
        }
        fun assertOriginal() {
            val displayed = artwork(NativeReaderSelectionHandle.Start)
            assertEquals((field("startHandle") as PointF).y, displayed.top, .001f)
        }
        fun assertNaturalPair() {
            val row = requireNotNull(list.findContainingItemView(image)) as NativeMarkdownDiagramRow
            val params = row.layoutParams as RecyclerView.LayoutParams
            assertEquals(ViewGroup.LayoutParams.WRAP_CONTENT, params.height)
            assertEquals(0, params.bottomMargin)
            assertTrue("Use the real natural-size formula, not the 220dp surrogate", row.height < row.context.readerDp(220))
            assertEquals("The TeX article path trims the next paragraph's leading newline", 'T', text.text[0])
            val start = artwork(NativeReaderSelectionHandle.Start)
            val end = artwork(NativeReaderSelectionHandle.End)
            assertTrue("Exercise an accepted two-grip placement, not the ordinary side fallback",
                field("pairedGripPlacement") as Boolean)
            assertShifted()
            assertTrue("The successful grip must sit beside the trailing artwork", start.right < end.left)
            val visible = Rect()
            val root = Point()
            assertTrue(list.getGlobalVisibleRect(visible, root))
            assertTrue(text.getGlobalVisibleRect(visible))
            val nextTop = (visible.top - root.y).toFloat()
            assertTrue("Stacking both full artworks must reproduce the rejected production candidate", end.bottom + 1f + start.height() > nextTop)
            assertTrue("The sideways candidate must clear the entire next holder without relaxing ink bounds", start.bottom <= nextTop)
        }
        fun atomEdge(index: Int, end: Boolean): PointF {
            val area = requireNotNull(image.labelViewport())
            val a = IntArray(2).also(image::getLocationOnScreen)
            val b = IntArray(2).also(list::getLocationOnScreen)
            val atom = page.glyphs.single { it.start == index }
            return PointF(a[0] - b[0] + area.left + (if (end) atom.right else atom.left) * area.width(),
                a[1] - b[1] + area.top + atom.bottom * area.height())
        }
        fun grab(endpoint: NativeReaderSelectionHandle, nearEdge: Boolean = false): Grab {
            val actual = grips()
            val bounds = RectF().also { assertTrue(actual.copyCompleteArtworkBounds(endpoint, it)) }
            val x = if (!nearEdge) bounds.centerX() else
                if (endpoint == NativeReaderSelectionHandle.Start) bounds.left + 1f else bounds.right - 1f
            val point = PointF(x, bounds.centerY())
            assertEquals(endpoint, actual.pick(point.x, point.y))
            val start = endpoint == NativeReaderSelectionHandle.Start
            val anchor = field(if (start) "startHandle" else "endHandle") as PointF
            val hitY = field(if (start) "startHandleHitY" else "endHandleHitY") as Float
            val gesture = Grab(maxOf(SystemClock.uptimeMillis(), lastDown + 1).also { lastDown = it }, point, PointF(anchor.x, hitY))
            send(gesture, MotionEvent.ACTION_DOWN)
            return gesture
        }
        private fun visibleInput() = Rect().also { assertTrue(list.getLocalVisibleRect(it)); assertFalse(it.isEmpty) }

        private fun followingTextEnd(): Int {
            val start = prepared.text.indexOf(text.text.toString())
            assertTrue("The following paragraph must have an exact canonical source binding", start >= 0)
            assertEquals("The canonical paragraph binding must be unique", start, prepared.text.lastIndexOf(text.text.toString()))
            return start + text.text.length
        }

        private fun atVisibleTarget(endpoint: NativeReaderSelectionHandle): Boolean =
            if (endpoint == NativeReaderSelectionHandle.Start) {
                image.documentRange?.let { it.startOffset == 0 && it.endOffset == 4 } == true
            } else {
                val focus = field("focus") as MarkdownRangePoint
                focus.source == followingTextEnd() && focus.label < 0
            }

        fun assertVisibleTarget(endpoint: NativeReaderSelectionHandle) {
            assertTrue("The visible drag must reach the first atom or the complete following paragraph", atVisibleTarget(endpoint))
            if (endpoint == NativeReaderSelectionHandle.Start) assertRange(0, 4, "(x+y)/2")
            else {
                assertRange(2, 4, "y/2")
                assertEquals(2, (field("anchor") as MarkdownRangePoint).label)
            }
        }

        fun sweepToVisibleTarget(grab: Grab, endpoint: NativeReaderSelectionHandle): PointF {
            val visible = visibleInput()
            val leading = endpoint == NativeReaderSelectionHandle.Start
            val targetY = if (leading) atomEdge(0, false).y else {
                val location = IntArray(2).also(text::getLocationOnScreen)
                val origin = IntArray(2).also(list::getLocationOnScreen)
                val layout = requireNotNull(text.layout)
                (location[1] - origin[1] + text.totalPaddingTop - text.scrollY +
                    layout.getLineBaseline(layout.lineCount - 1)).toFloat()
            }
            val edge = if (leading) visible.left.toFloat() else visible.right - 1f
            val y = grab.down.y + targetY - grab.anchor.y
            // Include subpixel samples near an edge grab; no synthetic negative/off-window input.
            for (step in 1..256) {
                val point = PointF(grab.down.x + (edge - grab.down.x) * (step / 256f), y)
                send(grab, MotionEvent.ACTION_MOVE, point)
                if (atVisibleTarget(endpoint)) return point
            }
            throw AssertionError("Visible edge sweep could not reach the canonical target for $endpoint")
        }

        fun pointerAt(grab: Grab, anchor: PointF) = PointF(grab.down.x + anchor.x - grab.anchor.x, grab.down.y + anchor.y - grab.anchor.y)
        fun send(grab: Grab, action: Int, point: PointF = grab.down) {
            val visible = visibleInput()
            assertTrue("Pointer must be finite and physically inside the visible list: $point in $visible",
                point.x.isFinite() && point.y.isFinite() && point.x >= visible.left && point.x < visible.right &&
                    point.y >= visible.top && point.y < visible.bottom)
            val event = MotionEvent.obtain(grab.time, maxOf(SystemClock.uptimeMillis(), grab.time + 1), action, point.x, point.y, 0)
            try {
                assertTrue(selection.onTouchEvent(event))
                // Model the placement update between frames: its changing pair eligibility must
                // not replace or discard the active gesture's frozen coordinate mapping.
                update()
            } finally { event.recycle() }
        }
        fun extendToText() {
            val node = text.createAccessibilityNodeInfo()
            val action = try { node.actionList.single { it.label?.toString() == "Extend selection to end of this text" }.id }
                finally { node.recycle() }
            assertTrue(text.performAccessibilityAction(action, null))
        }
        fun copyExpected(expected: String, target: View = image) {
            check(originalClip?.let { clip -> (0 until clip.itemCount).all {
                clip.getItemAt(it).uri == null && clip.getItemAt(it).intent == null && clip.getItemAt(it).text != null
            } } != false) { "A restorable plain-text clipboard is required" }
            copied = true
            assertTrue(target.performAccessibilityAction(AccessibilityNodeInfo.ACTION_COPY, null))
            assertEquals(expected, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        }
        override fun close() {
            try { ui {
                try { reader?.dispose() ?: if (::selection.isInitialized) selection.close() else Unit }
                finally {
                    scope.cancel()
                    if (::list.isInitialized) list.adapter = null
                    if (copied) originalClip?.let(clipboard::setPrimaryClip) ?: clipboard.clearPrimaryClip()
                    dialog?.dismiss()
                }
            } } finally { scenario.close() }
        }
    }
}
