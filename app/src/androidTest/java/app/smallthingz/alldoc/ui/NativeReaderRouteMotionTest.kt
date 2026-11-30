package app.smallthingz.alldoc.ui

import android.animation.ValueAnimator
import android.os.SystemClock
import android.view.View
import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.Button
import smallthingz.ui.components.NativeMaterialButtonView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.activity.OnBackPressedCallback
import androidx.activity.BackEventCompat
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class NativeReaderRouteMotionTest {
    @Test fun openingCancelBelongsToTheLastBoundRequest() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            val first = java.io.File(fixture.context.root, "first-opening.fb2").apply { writeText("<FictionBook><body><section><p>First</p></section></body></FictionBook>") }
            val second = java.io.File(fixture.context.root, "second-opening.fb2").apply { writeText("<FictionBook><body><section><p>Second</p></section></body></FictionBook>") }
            fixture.launch()
            launchReaderTestActivity().use { scenario ->
                scenario.onActivity { activity ->
                    val model = fixture.reader
                    val route = NativeReaderDocumentRoute(activity, model, {}, {}, {})
                    activity.setContentView(route.view)
                    try {
                        model.open(android.net.Uri.fromFile(first))
                        route.bind(true)
                        val button = nativeTestViews(route.view).filterIsInstance<NativeMaterialButtonView>().single {
                            it.isShown && it.label.getText() == "Cancel"
                        }
                        val firstOwner = model.documentId
                        // A replacement may arrive before the host's posted bind redraws the opening surface.
                        model.open(android.net.Uri.fromFile(second))
                        val secondOwner = model.documentId
                        assertNotEquals(firstOwner, secondOwner)
                        assertTrue(model.loading)
                        button.performClick()
                        assertEquals(secondOwner, model.documentId)
                        assertTrue("Old Cancel must leave the replacement opening", model.loading)
                        assertFalse(model.openingCancelled)

                        route.bind(true)
                        assertTrue(button.performClick())
                        assertTrue(model.openingCancelled)
                        assertFalse(model.loading)
                    } finally {
                        model.cancelLoading()
                        route.dispose()
                    }
                }
            }
        }
    }

    @Test fun backClearsPageSelectionBeforeLeavingTheReader() = ReaderPersistenceTest().Fixture().use { fixture ->
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 35)
        val file = java.io.File(fixture.context.root, "selection-back.pdf")
        val pdf = android.graphics.pdf.PdfDocument()
        try {
            val page = pdf.startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(240, 320, 1).create())
            page.canvas.drawText("Selected word", 32f, 120f, android.graphics.Paint().apply { textSize = 24f })
            pdf.finishPage(page)
            file.outputStream().use(pdf::writeTo)
        } finally { pdf.close() }
        fixture.launch(width = 720)
        fixture.act { it.open(android.net.Uri.fromFile(file)) }
        launchReaderTestActivity().use { scenario ->
            lateinit var host: NativeReaderHost
            var ownedHost: NativeReaderHost? = null
            lateinit var reader: NativeReaderDocumentRoute
            var home: Probe? = null
            val deadline = ReaderNativePortDeadline()
            fun await(condition: () -> Boolean) {
                val end = deadline.conditionDeadline()
                while (true) {
                    deadline.check(end)
                    var ready = false
                    scenario.onActivity { ready = condition() }
                    if (ready) return
                    SystemClock.sleep(20)
                }
            }
            deadline.awaitModel(fixture) { !it.loading && it.info?.supportsPointSelection == true && it.pageImages.isNotEmpty() }
            try {
                scenario.onActivity { activity ->
                    host = NativeReaderHost(activity, activity, fixture.reader, null, { false }, { name ->
                        when (name) {
                            "home" -> Probe(Button(activity)).also { home = it }
                            "reader" -> NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {}).also { reader = it }
                            else -> error("Unexpected route: $name")
                        }
                    }, null, {}, {}, { _, _ -> }, {})
                    ownedHost = host
                    activity.setContentView(host)
                    host.start()
                }
                val identity = fixture.reader.documentId
                lateinit var pages: NativeReaderPages
                await {
                    nativeTestViews(reader.view).filterIsInstance<NativeReaderPages>().firstOrNull {
                        it.isShown && it.pageGeometry(0) != null && it.displayedPageBitmap(0) != null
                    }?.let { pages = it } != null && reader.canPredictBack()
                }
                var down = 0L
                var x = 0f
                var y = 0f
                fun send(action: Int) {
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
                    try { pages.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                scenario.onActivity {
                    val page = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                    val geometry = requireNotNull(pages.pageGeometry(0))
                    val hit = geometry.itemAt(66f / 240f, (111f / 320f) * geometry.fullHeight)
                    x = page.left + hit.x
                    y = page.top + hit.y
                    down = SystemClock.uptimeMillis()
                    send(MotionEvent.ACTION_DOWN)
                }
                SystemClock.sleep(android.view.ViewConfiguration.getLongPressTimeout().toLong() + 100)
                scenario.onActivity { send(MotionEvent.ACTION_UP) }
                await { nativeTestAction(pages, "Clear text selection") != null }
                fun handleBounds(id: Int): android.graphics.Rect {
                    val page = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                    val node = requireNotNull(nativeTestSelectionHandleProvider(page)?.createAccessibilityNodeInfo(id))
                    val screen = IntArray(2).also(page::getLocationOnScreen)
                    val window = IntArray(2).also(page::getLocationInWindow)
                    return try { android.graphics.Rect().also(node::getBoundsInScreen).apply {
                        offset(window[0] - screen[0], window[1] - screen[1])
                    } }
                    finally { @Suppress("DEPRECATION") node.recycle() }
                }
                lateinit var selectionToolbar: View
                lateinit var grips: List<android.graphics.Rect>
                scenario.onActivity { activity ->
                    selectionToolbar = nativeTestViews(activity.window.decorView).single {
                        it.accessibilityPaneTitle == "Text selection actions"
                    }
                    grips = (1..2).map(::handleBounds)
                    val origin = IntArray(2).also(pages::getLocationInWindow)
                    // Reserve the space above the selection just as visible reader chrome can.
                    pages.updateSelectionInsets(identity, ReaderSelectionToolbarInsets(top = grips.minOf { it.top } - origin[1]))
                }
                await {
                    nativeHomeBounds(selectionToolbar, clipped = false)?.let { toolbar ->
                        toolbar.top >= grips.maxOf { it.bottom }
                    } == true
                }
                scenario.onActivity {
                    val toolbar = requireNotNull(nativeHomeBounds(selectionToolbar, clipped = false))
                    val visible = requireNotNull(nativeHomeBounds(pages))
                    assertTrue("The toolbar must remain inside the reading pane", toolbar.bottom <= visible.bottom)
                    assertFalse(reader.canPredictBack())
                    host.followBack(.5f)
                    assertNull(reader.view.clipBounds)
                    assertNotNull(nativeTestAction(pages, "Clear text selection"))
                    assertTrue(host.pop())
                    assertNull(nativeTestAction(pages, "Clear text selection"))
                    assertTrue(fixture.reader.readerVisible)
                    assertEquals(identity, fixture.reader.documentId)
                    assertTrue(reader.canPredictBack())
                    assertTrue(host.pop())
                }
                await { !fixture.reader.readerVisible && home?.active == true }
            } finally { scenario.onActivity { ownedHost?.dispose() } }
        }
    }

    @Test fun predictiveCancelRestoresInputAndCommittedExitRejectsRetainedActions() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            launchReaderTestActivity().use { scenario ->
                lateinit var host: NativeReaderHost
                val surfaces = mutableMapOf<String, Probe>()
                val partialExit = AtomicBoolean()
                val frameFailure = AtomicReference<Throwable>()
                var frameObserver: Runnable? = null
                scenario.onActivity { activity ->
                    host = NativeReaderHost(activity, activity, fixture.reader, null, { false }, { name ->
                        Probe(Button(activity)).also { surfaces[name] = it }
                    }, null, {}, {}, { _, _ -> }, {})
                    activity.setContentView(host)
                    host.start()
                    host.push("examples")
                    activity.onBackPressedDispatcher.addCallback(activity, object : OnBackPressedCallback(true) {
                        override fun handleOnBackPressed() { host.pop() }
                        override fun handleOnBackProgressed(backEvent: BackEventCompat) { host.followBack(backEvent.progress) }
                        override fun handleOnBackCancelled() { host.cancelBack() }
                    })
                }
                var ready = false
                val readyDeadline = SystemClock.uptimeMillis() + 5000
                while (!ready && SystemClock.uptimeMillis() < readyDeadline) {
                    scenario.onActivity {
                        val examples = requireNotNull(surfaces["examples"])
                        ready = examples.active && examples.view.isLaidOut && examples.view.width > 0 &&
                            examples.view.height > 0 && examples.view.clipBounds == null &&
                            surfaces["home"]?.view?.visibility == View.GONE
                    }
                    if (!ready) SystemClock.sleep(20)
                }
                assertTrue("The measured examples route must complete its entrance before Back input", ready)
                scenario.onActivity { activity ->
                    val home = requireNotNull(surfaces["home"])
                    val examples = requireNotNull(surfaces["examples"])
                    assertTrue(examples.active)
                    assertTrue(examples.button.requestFocus())
                    examples.button.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                    examples.button.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
                    assertEquals(1, examples.activations)
                    host.setPanelVisible(true)
                    assertFalse(examples.active)
                    examples.button.performClick()
                    assertEquals("A modal panel owns input", 1, examples.activations)
                    host.setPanelVisible(false)
                    assertTrue(examples.active)
                    activity.onBackPressedDispatcher.dispatchOnBackStarted(BackEventCompat(0f, 100f, 0f, BackEventCompat.EDGE_LEFT))
                    activity.onBackPressedDispatcher.dispatchOnBackProgressed(BackEventCompat(100f, 100f, .5f, BackEventCompat.EDGE_LEFT))
                    assertFalse(examples.active)
                    assertFalse(home.active)
                    val predictiveClip = requireNotNull(examples.view.clipBounds)
                    assertEquals("Predictive Back keeps the outgoing surface stationary", 0f, examples.view.translationX, 0f)
                    assertEquals(0f, examples.view.translationY, 0f)
                    assertEquals(0, predictiveClip.left)
                    assertEquals(examples.view.width, predictiveClip.right)
                    assertEquals("The revealed portion stays anchored at the bottom", examples.view.height, predictiveClip.bottom)
                    assertEquals("Half progress hides half the surface", examples.view.height / 2f,
                        predictiveClip.height().toFloat(), 1f)
                    examples.button.performClick()
                    home.button.performClick()
                    assertEquals(1, examples.activations)
                    assertEquals(0, home.activations)
                    activity.onBackPressedDispatcher.dispatchOnBackCancelled()
                    assertTrue(examples.active)
                    assertEquals("Cancellation preserves surface geometry", 0f, examples.view.translationX, 0f)
                    assertEquals(0f, examples.view.translationY, 0f)
                    assertNull("Cancellation releases the owned reveal clip", examples.view.clipBounds)
                    examples.button.performClick()
                    assertEquals(2, examples.activations)
                    if (ValueAnimator.areAnimatorsEnabled()) {
                        val observer = object : Runnable {
                            override fun run() {
                                try {
                                    val clip = examples.view.clipBounds
                                    if (clip != null && clip.top > 1 && clip.top < examples.view.height - 1) {
                                        assertEquals(0f, examples.view.translationX, 0f)
                                        assertEquals(0f, examples.view.translationY, 0f)
                                        assertEquals(examples.view.height, clip.bottom)
                                        examples.button.requestFocus()
                                        examples.button.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                                        examples.button.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
                                        assertEquals("Partial exit cannot reactivate focused content", 2, examples.activations)
                                        partialExit.set(true)
                                    } else if (!partialExit.get() && !home.active && host.isAttachedToWindow) {
                                        host.postOnAnimation(this)
                                    }
                                } catch (failure: Throwable) { frameFailure.set(failure) }
                            }
                        }
                        frameObserver = observer
                        host.postOnAnimation(observer)
                    }
                    activity.onBackPressedDispatcher.onBackPressed()
                    examples.button.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                    examples.button.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
                    examples.button.performClick()
                    val now = SystemClock.uptimeMillis()
                    val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 5f, 5f, 0)
                    val up = MotionEvent.obtain(now, now + 20, MotionEvent.ACTION_UP, 5f, 5f, 0)
                    try { examples.button.dispatchTouchEvent(down); examples.button.dispatchTouchEvent(up) }
                    finally { down.recycle(); up.recycle() }
                    assertEquals("A retired route cannot accept queued input", 2, examples.activations)
                    if (ValueAnimator.areAnimatorsEnabled()) assertFalse(home.active)
                }
                val deadline = SystemClock.uptimeMillis() + 5000
                var settled = false
                while (!settled && SystemClock.uptimeMillis() < deadline) {
                    frameFailure.get()?.let { throw it }
                    scenario.onActivity { settled = surfaces["home"]?.active == true }
                    if (!settled) SystemClock.sleep(20)
                }
                assertTrue("Home did not regain input after exit", settled)
                scenario.onActivity {
                    val examples = requireNotNull(surfaces["examples"])
                    assertEquals(View.GONE, examples.view.visibility)
                    assertNull("A completed exit must release its clip before this retained route can reopen", examples.view.clipBounds)
                }
                if (ValueAnimator.areAnimatorsEnabled()) assertTrue("A partial exit frame was observed", partialExit.get())
                if (ValueAnimator.areAnimatorsEnabled()) {
                    scenario.onActivity {
                        host.push("examples")
                        assertTrue(host.pop())
                        host.setPanelVisible(true)
                    }
                    SystemClock.sleep(100)
                    var gated = false
                    val modalDeadline = SystemClock.uptimeMillis() + 5000
                    while (!gated && SystemClock.uptimeMillis() < modalDeadline) {
                        scenario.onActivity {
                            val examples = requireNotNull(surfaces["examples"])
                            gated = !examples.active && examples.view.translationX == 0f && examples.view.translationY == 0f &&
                                examples.view.clipBounds == null && examples.view.visibility == View.VISIBLE
                        }
                        if (!gated) SystemClock.sleep(20)
                    }
                    assertTrue("New modal must cancel the exit and own input", gated)
                    scenario.onActivity { host.setPanelVisible(false) }
                    var restored = false
                    val restoreDeadline = SystemClock.uptimeMillis() + 5000
                    while (!restored && SystemClock.uptimeMillis() < restoreDeadline) {
                        scenario.onActivity { restored = surfaces["examples"]?.active == true }
                        if (!restored) SystemClock.sleep(20)
                    }
                    assertTrue("Closing the modal restores the interrupted route", restored)
                    scenario.onActivity { assertTrue(host.pop()) }
                    var homeAgain = false
                    val homeDeadline = SystemClock.uptimeMillis() + 5000
                    while (!homeAgain && SystemClock.uptimeMillis() < homeDeadline) {
                        scenario.onActivity { homeAgain = surfaces["home"]?.active == true }
                        if (!homeAgain) SystemClock.sleep(20)
                    }
                    assertTrue(homeAgain)
                }
                scenario.onActivity { activity ->
                    frameObserver?.let(host::removeCallbacks)
                    requireNotNull(surfaces["home"]).button.performClick()
                    assertEquals(1, requireNotNull(surfaces["home"]).activations)
                    host.push("examples")
                    activity.onBackPressedDispatcher.dispatchOnBackStarted(BackEventCompat(0f, 100f, 0f, BackEventCompat.EDGE_LEFT))
                    activity.onBackPressedDispatcher.dispatchOnBackProgressed(BackEventCompat(100f, 100f, .4f, BackEventCompat.EDGE_LEFT))
                    activity.onBackPressedDispatcher.onBackPressed()
                    host.push("settings")
                }
                var replacementActive = false
                val replacementDeadline = SystemClock.uptimeMillis() + 5000
                while (!replacementActive && SystemClock.uptimeMillis() < replacementDeadline) {
                    scenario.onActivity { replacementActive = surfaces["settings"]?.active == true }
                    if (!replacementActive) SystemClock.sleep(20)
                }
                assertTrue("Superseding route did not acquire input", replacementActive)
                scenario.onActivity {
                    val old = requireNotNull(surfaces["examples"])
                    old.button.performClick()
                    assertEquals("Superseded exit cannot reactivate the old route", 2, old.activations)
                    assertNull("The superseded reveal must not leave a clipped retained route", old.view.clipBounds)
                    host.dispose()
                }
            }
        }
    }

    private class Probe(val button: Button) : NativeReaderRoute {
        var active = false
        var activations = 0
        init { button.setOnClickListener { if (active) activations++ } }
        override val view: View get() = button
        override fun bind(active: Boolean) { this.active = active }
        override fun canPredictBack() = true
        override fun dispose() { active = false }
    }
}
