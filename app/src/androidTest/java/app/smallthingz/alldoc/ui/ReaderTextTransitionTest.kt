package app.smallthingz.alldoc.ui

import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ActivityScenario
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.TextPosition
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Stable selectors now exercise the production native surfaces and their actual pixels/input. */
class ReaderTextTransitionTest {
    @get:org.junit.Rule val deadline = ReaderNativePortDeadline()

    @Test fun predictiveTextBackMovesPixelsCancelsAndCommitsOnlyOneLevel() = routeCase { scenario, model, route ->
        await(scenario) { text(route)?.childCount?.let { it > 0 } == true && route.followBack(0f) }
        var before = 0L
        scenario.onActivity {
            val container = requireNotNull(text(route)).parent as View
            before = digest(route.view)
            assertTrue(route.followBack(.5f))
            assertEquals(0f, container.translationX, 0f)
            assertEquals(1f, container.scaleX, 0f)
            assertEquals(container.height / 2f, requireNotNull(container.clipBounds).height().toFloat(), 1f)
            assertNotEquals("The partial clip changes painted pixels", before, digest(route.view))
            assertTrue(model.textMode)
            route.cancelBack()
        }
        await(scenario) { (requireNotNull(text(route)).parent as View).clipBounds == null }
        scenario.onActivity {
            assertEquals("Cancel restores pixels", before, digest(route.view))
            assertTrue(model.textMode)
            assertTrue(route.followBack(.5f)); assertTrue(route.handleBack())
            assertFalse("Commit leaves exactly text mode", model.textMode)
            assertNotNull("The document remains open", model.info)
        }
    }

    @Test fun appearanceRetentionRevokesOnOrdinaryBindingAndActivityPause() {
        var active = true
        var retain = false
        routeCase(binding = { active to retain }) { scenario, model, route ->
            val stateField = NativeReaderTextView::class.java.getDeclaredField("bound").apply { isAccessible = true }
            lateinit var readerText: NativeReaderTextView
            lateinit var opened: NativeReaderTextState
            fun state() = requireNotNull(stateField.get(readerText) as? NativeReaderTextState)
            await(scenario) {
                text(route)?.let { it.childCount > 0 && (stateField.get(it) as? NativeReaderTextState)?.active == true } == true
            }
            scenario.onActivity {
                readerText = requireNotNull(text(route))
                opened = state()
                assertEquals(model.documentId, opened.documentKey)
                assertNotNull("The existing fixture opens owned Markdown", opened.markdown)
                assertFalse(opened.retainInactiveDiagrams)
                // Retention is only for an inactive modal cover, never an active reader.
                retain = true
                route.bind(active, retain)
                assertTrue(state().active)
                assertFalse(state().retainInactiveDiagrams)
                active = false
                route.bind(active, retain)
                assertFalse(state().active)
                assertTrue("The same-document Appearance cover permits completed SVG retention", state().retainInactiveDiagrams)
                // A normal one-argument binding must revoke an already-inactive modal policy.
                retain = false
                route.bind(false)
                assertFalse(state().active)
                assertFalse("Ordinary inactive binding revokes modal retention", state().retainInactiveDiagrams)
                retain = true
                route.bind(active, retain)
                assertTrue(state().retainInactiveDiagrams)
            }
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.STARTED)
            scenario.onActivity {
                assertTrue("Pause qualification must not rely on view detachment", readerText.isAttachedToWindow)
                assertSame(readerText, text(route))
                assertFalse(state().active)
                assertFalse("A real pause revokes the still-open modal's retention", state().retainInactiveDiagrams)
                // A later collector emission cannot regrant retention while the owner is paused.
                route.bind(active, retain)
                assertFalse(state().retainInactiveDiagrams)
                assertEquals(opened.documentKey, state().documentKey)
            }
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            await(scenario) { !state().active && state().retainInactiveDiagrams }
            scenario.onActivity {
                assertSame("The resumed modal keeps the existing document surface", readerText, text(route))
                assertEquals(opened.documentKey, state().documentKey)
                assertEquals(opened.markdown, state().markdown)
                assertEquals(opened.text, state().text)
                active = true
                retain = false
                route.bind(true)
                assertTrue("Dismissing the modal restores reader input", state().active)
                assertFalse(state().retainInactiveDiagrams)
            }
        }
    }

    @Test fun realTextPreparesItsSavedAnchorAndPixelsBeforeReceivingInput() = textCase { owner ->
        val source = (0 until 200).joinToString("\n\n") { "Paragraph $it. Readable words at a retained position." }
        val anchor = TextPosition(source.indexOf("Paragraph 150."))
        owner.bind(owner.state.copy(text = null, loading = true, active = false, position = anchor))
        owner.await { owner.view.width > 0 }
        owner.main { assertEquals("Unprepared text cannot flash its first block", 0, owner.view.childCount) }
        owner.bind(owner.state.copy(text = source, loading = false))
        owner.await { marker(owner.view, "Paragraph 150.") != null }
        owner.main {
            val origin = IntArray(2).also(owner.view::getLocationOnScreen)
            assertTrue("Prepared anchor is placed at the viewport start", kotlin.math.abs(origin[1] - requireNotNull(marker(owner.view, "Paragraph 150.")).top) <= 2)
            assertTrue("Prepared text paints readable glyphs", darkPixels(owner.view) > 20)
            assertTrue(owner.view.createAccessibilityNodeInfo().actionList.none { it.label == "Zoom in" })
            assertEquals("Preparation does not publish user movement", 0, owner.writes.get())
            val before = owner.view.computeVerticalScrollOffset()
            owner.bind(owner.state.copy(active = true))
            assertEquals("Input handoff must not restore again", before, owner.view.computeVerticalScrollOffset())
        }
    }

    @Test fun retainedNativeTextZoomActionsRejectInactiveAndSearchOwnership() = textCase { owner ->
        owner.bind(owner.state.copy(text = "Owned native text ".repeat(80), position = TextPosition(zoom = 1.25f)))
        owner.await { owner.view.childCount > 0 }
        var actions = emptyMap<String, Int>()
        owner.main {
            actions = owner.view.createAccessibilityNodeInfo().actionList.filter { it.label?.toString() in setOf("Zoom in", "Zoom out", "Reset zoom") }.associate { it.label.toString() to it.id }
            assertEquals(3, actions.size)
            for (state in listOf(owner.state.copy(active = false), owner.state.copy(searching = true))) {
                owner.bind(state)
                val before = owner.position.get()
                actions.forEach { (label, id) -> assertFalse("Retained $label rejects revoked ownership", owner.view.performAccessibilityAction(id, null)) }
                assertEquals(before, owner.position.get())
            }
            owner.bind(owner.state.copy(active = true, searching = false))
        }
        lateinit var bar: NativeReaderFindBar
        var count = 1
        var allowed = true
        owner.main { activity -> bar = NativeReaderFindBar(activity); owner.root.addView(bar, FrameLayout.LayoutParams(-1, -2)) }
        fun bindBar(active: Boolean, pending: Boolean = false) = owner.main {
            bar.bind("Owned", if (pending) "Searching…" else "$count / 80", !pending, false, false, false, active,
                { allowed }, {}, { count = Math.floorMod(count - 1 + it, 80) + 1 }, {}, {})
        }
        try {
            bindBar(true, true)
            owner.await { all(bar).filterIsInstance<TextView>().any { it.isShown && it.text.toString() == "Searching…" } }
            owner.main {
                assertTrue(all(bar).filter { it.contentDescription in listOf("Next match", "Previous match") }.all { !it.isEnabled })
                bar.captureStep(1)(); assertEquals(1, count)
            }
            owner.frames()
            owner.main { assertTrue(all(bar).filterIsInstance<TextView>().any { it.text.toString() == "Searching…" }) }
            bindBar(true)
            lateinit var next: () -> Unit
            lateinit var previous: () -> Unit
            owner.main { next = bar.captureStep(1); previous = bar.captureStep(-1); allowed = false; next(); assertEquals(1, count); previous(); assertEquals(1, count) }
            bindBar(false)
            owner.main { allowed = true; next(); assertEquals(1, count); previous(); assertEquals(1, count) }
            bindBar(true)
            owner.main {
                next(); assertEquals("Inactive actions cannot revive", 1, count)
                bar.captureStep(1)(); assertEquals(2, count)
                bar.captureStep(-1)(); assertEquals(1, count)
                val old = bar.captureStep(1); bar.release(); old(); assertEquals(1, count)
            }
        } finally { owner.cleanup { bar.release(); owner.root.removeView(bar) } }
        assertTrue("This physical-device animation qualification requires enabled animations", ValueAnimator.areAnimatorsEnabled())
        val stopped = AtomicReference<TextPosition>()
        owner.onPosition = { value -> if (value.zoom > 1.25f && value.zoom < 1.5625f && stopped.compareAndSet(null, value)) owner.bind(owner.state.copy(active = false, position = value)) }
        owner.main { assertTrue(owner.view.performAccessibilityAction(requireNotNull(actions["Zoom in"]), null)) }
        owner.await { stopped.get() != null }; owner.frames()
        owner.main {
            assertEquals("Revocation keeps the applied intermediate pose", stopped.get(), owner.position.get())
            owner.onPosition = {}; owner.bind(owner.state.copy(active = true, position = requireNotNull(stopped.get())))
            assertTrue(owner.view.performAccessibilityAction(requireNotNull(actions["Zoom in"]), null))
        }
        owner.await { owner.position.get().zoom >= stopped.get().zoom * 1.25f - .001f }
    }

    @Test fun nativeTextCopyAcrossAnArtificialChunkBoundaryPreservesAuthoredSpaces() = textCase { owner ->
        val source = "x ".repeat(297) + "alpha  beta" + " tail".repeat(80)
        assertTrue(source.take(600).endsWith("alpha ") && source.drop(600).startsWith(" beta"))
        owner.bind(owner.state.copy(text = source, position = TextPosition(594, zoom = 2f)))
        owner.await { marker(owner.view, "alpha") != null && marker(owner.view, "beta") != null }
        val sentinel = "owned-copy-${UUID.randomUUID()}"
        var old: ClipData? = null
        var owned = false
        var held = false
        var down = 0L
        var last = PointF()
        fun touch(action: Int, point: PointF) = owner.main {
            if (action == MotionEvent.ACTION_DOWN) { down = SystemClock.uptimeMillis(); held = true }
            last = point
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, point.x, point.y, 0)
            try { owner.view.dispatchTouchEvent(event) } finally { event.recycle() }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) held = false
        }
        fun select() {
            var start = PointF(); var end = PointF()
            owner.main {
                val origin = IntArray(2).also(owner.view::getLocationOnScreen)
                val first = requireNotNull(marker(owner.view, "alpha")); val second = requireNotNull(marker(owner.view, "beta"))
                start = PointF(first.exactCenterX() - origin[0], first.exactCenterY() - origin[1])
                end = PointF(second.right.toFloat() - origin[0], second.exactCenterY() - origin[1])
            }
            touch(MotionEvent.ACTION_DOWN, start)
            SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 80)
            repeat(8) { i -> touch(MotionEvent.ACTION_MOVE, PointF(start.x + (end.x - start.x) * (i + 1) / 8, start.y + (end.y - start.y) * (i + 1) / 8)) }
            touch(MotionEvent.ACTION_UP, end)
        }
        fun clip(): String? { var value: String? = null; owner.main { value = it.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString() }; return value }
        try {
            owner.main { activity ->
                val clipboard = activity.getSystemService(ClipboardManager::class.java)
                old = clipboard.primaryClip
                check(old?.let { clip -> (0 until clip.itemCount).all { clip.getItemAt(it).let { item -> item.text != null && item.uri == null && item.intent == null } } } != false) { "A restorable text clipboard is required" }
                clipboard.setPrimaryClip(ClipData.newPlainText(sentinel, sentinel)); owned = true
            }
            select(); owner.main { assertTrue(key(owner.view, KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON)) }
            assertEquals("Pointer selection preserves both authored spaces", "alpha  beta", clip())
            owner.main { it.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(sentinel, sentinel)) }
            owner.bind(owner.state.copy(active = false))
            owner.main { assertFalse(key(owner.view, KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON)) }; assertEquals(sentinel, clip())
            owner.bind(owner.state.copy(active = true, searching = true)); select()
            owner.main { assertFalse(key(owner.view, KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON)) }; assertEquals(sentinel, clip())
            owner.bind(owner.state.copy(searching = false)); select()
            owner.main { assertTrue(key(owner.view, KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON)) }; assertEquals("alpha  beta", clip())
        } finally { owner.cleanup { activity ->
            if (held) { val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, last.x, last.y, 0); try { owner.view.dispatchTouchEvent(event) } finally { event.recycle() } }
            if (owned) {
                val clipboard = activity.getSystemService(ClipboardManager::class.java); val current = clipboard.primaryClip
                if (current?.itemCount == 1 && current.getItemAt(0).text?.toString() in setOf(sentinel, "alpha  beta", "alpha \n beta")) old?.let(clipboard::setPrimaryClip) ?: clipboard.clearPrimaryClip()
            }
        } }
    }

    @Test fun nativeTextSelectionFocusKeepsPageKeysAndRejectsRetiredInput() = textCase { owner ->
        owner.bind(owner.state.copy(text = (0 until 400).joinToString("\n") { "Paragraph $it keeps its authored reading position." }, position = TextPosition(zoom = 1.25f)))
        owner.await { owner.view.childCount > 0 }
        owner.main { assertTrue(owner.view.requestFocus()); assertTrue(key(owner.view, KeyEvent.KEYCODE_PAGE_DOWN)) }
        owner.await { owner.position.get().offset > 0 }; val advanced = owner.position.get().offset
        owner.main { assertTrue(key(owner.view, KeyEvent.KEYCODE_PAGE_UP)) }; owner.await { owner.position.get().offset < advanced }
        owner.main {
            owner.bind(owner.state.copy(active = false, position = owner.position.get()))
            val before = owner.position.get(); assertFalse(key(owner.view, KeyEvent.KEYCODE_PAGE_DOWN)); assertEquals(before, owner.position.get())
        }
    }

    @Test fun realReaderPublishesTheFinalPresentAnchorWhileAppearanceCoversInput() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            val file = File(fixture.context.root, "owned-present.pdf")
            val pdf = PdfDocument()
            try {
                repeat(3) { i -> val page = pdf.startPage(PdfDocument.PageInfo.Builder(240, 320, i + 1).create()); page.canvas.drawColor(Color.WHITE); page.canvas.drawText("Page ${i + 1}", 20f, 50f, android.graphics.Paint().apply { textSize = 24f }); pdf.finishPage(page) }
                file.outputStream().use(pdf::writeTo)
            } finally { pdf.close() }
            fixture.launch(width = 720); fixture.act { it.open(Uri.fromFile(file)) }; deadline.awaitModel(fixture) { !it.loading && it.info?.pageCount == 3 && it.pageImages.isNotEmpty() }
            fixture.act { it.choosePageView(true) }
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                var collector: Job? = null; var active = true; var covered = false; var probe: Runnable? = null
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, { panel -> if (panel == "appearance") { active = false; route.bind(false); covered = true } }, {})
                        activity.setContentView(route.view); collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(active) } }; route.bind(true)
                    }
                    await(scenario) { all(route.view).filterIsInstance<NativeReaderPages>().any { it.isShown && it.childCount > 0 } }
                    scenario.onActivity {
                        val pages = all(route.view).filterIsInstance<NativeReaderPages>().single { it.isShown }
                        val first = pages.getChildAt(0); val start = first.left
                        probe = object : Runnable { override fun run() {
                            if (covered) return
                            val moved = start - first.left
                            if (moved > 0 && moved < pages.width) requireNotNull(all(route.view).firstOrNull { it.contentDescription == "Reading appearance" }).performClick()
                            else pages.postOnAnimation(this)
                        } }
                        pages.postOnAnimation(requireNotNull(probe)); pages.requestFocus(); assertTrue(key(pages, KeyEvent.KEYCODE_PAGE_DOWN))
                    }
                    await(scenario) { covered }
                    await(scenario) { fixture.reader.anchorPage == 1 && kotlin.math.abs(fixture.reader.pageFraction) < .0001f }
                    scenario.onActivity { assertFalse(key(all(route.view).filterIsInstance<NativeReaderPages>().single(), KeyEvent.KEYCODE_PAGE_DOWN)) }
                } finally { scenario.onActivity { probe?.let { action -> all(route.view).forEach { it.removeCallbacks(action) } }; collector?.cancel(); route.dispose() } }
            }
        }
    }

    /** Native parity already asserts consecutive painted frames, revoked touch/key/Back and outgoing-view release. */
    @Test fun crossfadeRetainsPixelsWithoutTwoInputOwnersAndReleasesOutgoingContent() {
        assertTrue("This physical-device crossfade qualification requires enabled animations", ValueAnimator.areAnimatorsEnabled())
        NativeReaderCrossfadeTest().pageToTextCrossfadeRetainsPixelsAndBlocksOutgoingInputUntilSettled()
    }

    private fun textCase(block: (TextOwner) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try { launchReaderTestActivity().use { scenario ->
            val owner = TextOwner(scenario, scope)
            try { owner.mount(); block(owner) } finally { owner.cleanup { owner.view.dispose(); owner.root.removeAllViews() } }
        } } finally { scope.cancel() }
    }
    private inner class TextOwner(val scenario: ActivityScenario<ReaderTestActivity>, val scope: CoroutineScope) {
        lateinit var root: FrameLayout; lateinit var view: NativeReaderTextView
        var state = NativeReaderTextState(9903, null, null, false, TextPosition(), Color.BLACK, Color.WHITE, "", true)
        val position = AtomicReference(TextPosition()); val writes = AtomicInteger(); var onPosition: (TextPosition) -> Unit = {}
        fun mount() = main { activity ->
            root = FrameLayout(activity)
            view = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks({ _, value -> position.set(value); writes.incrementAndGet(); onPosition(value) }, {}, { _, _ -> }, { _, _, _ -> }))
            root.addView(view, FrameLayout.LayoutParams(activity.readerDp(300), activity.readerDp(400))); activity.setContentView(root)
        }
        fun bind(value: NativeReaderTextState) {
            if (Looper.myLooper() == Looper.getMainLooper()) { state = value; view.bind(value) }
            else main { state = value; view.bind(value) }
        }
        fun main(block: (ReaderTestActivity) -> Unit) { deadline.check(); scenario.onActivity { block(it) }; deadline.check() }
        fun cleanup(block: (ReaderTestActivity) -> Unit) { scenario.onActivity { block(it) } }
        fun await(condition: () -> Boolean) = this@ReaderTextTransitionTest.await(scenario, condition)
        fun frames() { val frames = AtomicInteger(); main { view.postOnAnimation { frames.incrementAndGet(); view.postOnAnimation { frames.incrementAndGet() } } }; await { frames.get() == 2 } }
    }
    private fun routeCase(binding: () -> Pair<Boolean, Boolean> = { true to false },
        block: (ActivityScenario<ReaderTestActivity>, ReaderModel, NativeReaderDocumentRoute) -> Unit) = ReaderPersistenceTest().Fixture().use { fixture ->
        val source = File(fixture.context.root, "owned-back.md").apply { writeText("# Owned heading\n\nReadable text for predictive back.\n") }
        fixture.launch(width = 0); fixture.act { it.open(Uri.fromFile(source)) }; deadline.awaitModel(fixture) { !it.loading && it.info != null }
        fixture.act { it.setTextMode(true) }; deadline.awaitModel(fixture) { it.textMode && !it.textLoading && (it.text != null || it.markdown != null) }
        launchReaderTestActivity().use { scenario ->
            lateinit var route: NativeReaderDocumentRoute; var collector: Job? = null
            try {
                scenario.onActivity { activity ->
                    route = NativeReaderDocumentRoute(activity, fixture.reader, { fail("Text Back left the document") }, {}, {})
                    activity.setContentView(route.view)
                    fun bindCurrent() { val (active, retain) = binding(); route.bind(active, retain) }
                    collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { bindCurrent() } }
                    bindCurrent()
                }
                block(scenario, fixture.reader, route)
            } finally { scenario.onActivity { collector?.cancel(); route.dispose() } }
        }
    }
    private fun await(scenario: ActivityScenario<ReaderTestActivity>, condition: () -> Boolean) {
        val end = deadline.conditionDeadline()
        while (true) { deadline.check(end); var ready = false; scenario.onActivity { ready = condition() }; deadline.check(end); if (ready) return; SystemClock.sleep(20) }
    }
    companion object {
        private fun all(view: View): List<View> = buildList { add(view); if (view is ViewGroup) for (i in 0 until view.childCount) addAll(all(view.getChildAt(i))) }
        private fun text(route: NativeReaderDocumentRoute) = all(route.view).filterIsInstance<NativeReaderTextView>().firstOrNull { it.isShown }
        private fun key(view: View, code: Int, modifiers: Int = 0): Boolean {
            val now = SystemClock.uptimeMillis(); val result = view.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, modifiers)); view.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0, modifiers)); return result
        }
        private fun marker(root: View, marker: String): Rect? {
            for (view in all(root).filterIsInstance<TextView>()) {
                val start = view.text.toString().indexOf(marker); val layout = view.layout ?: continue; if (start < 0) continue
                val line = layout.getLineForOffset(start); val location = IntArray(2).also(view::getLocationOnScreen)
                val left = location[0] + view.totalPaddingLeft - view.scrollX; val top = location[1] + view.totalPaddingTop - view.scrollY
                val bounds = Rect(left + layout.getPrimaryHorizontal(start).toInt(), top + layout.getLineTop(line), left + layout.getPrimaryHorizontal(start + marker.length).toInt(), top + layout.getLineBottom(line))
                val visible = Rect(); if (view.getGlobalVisibleRect(visible) && visible.contains(bounds)) return bounds
            }; return null
        }
        private fun digest(view: View): Long = pixels(view) { bitmap -> var value = 17L; for (y in 0 until bitmap.height step 2) for (x in 0 until bitmap.width step 2) value = value * 31 + bitmap.getPixel(x, y); value }
        private fun darkPixels(view: View): Int = pixels(view) { bitmap -> var count = 0; for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) { val p = bitmap.getPixel(x, y); if (Color.alpha(p) > 128 && Color.red(p) < 100 && Color.green(p) < 100 && Color.blue(p) < 100) count++ }; count }
        private fun <T> pixels(view: View, read: (Bitmap) -> T): T {
            val bitmap = Bitmap.createBitmap(view.width.coerceAtLeast(1), view.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            try { bitmap.eraseColor(Color.WHITE); view.draw(Canvas(bitmap)); return read(bitmap) } finally { bitmap.recycle() }
        }
    }
}
