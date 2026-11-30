package app.smallthingz.alldoc.ui

import android.graphics.Rect
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import app.smallthingz.alldoc.ReaderTestActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class NativeReaderTextInsetsTest {
    @Test fun findWithImeUsesOneBottomInsetAndRemovesDockRunway() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            val file = File(fixture.context.root, "insets.md").apply { writeText("# Header\n\nSearchable document.\n") }
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(file)) }
            fixture.await { !it.loading && it.info != null }
            fixture.act { it.setTextMode(true) }
            fixture.await { it.textMode && !it.textLoading && (it.text != null || it.markdown != null) }
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                var collector: Job? = null
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                        activity.setContentView(route.view)
                        collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(true) } }
                        route.bind(true)
                    }
                    await(scenario) { findText(route.view)?.isShown == true && findDescription(route.view, "Find")?.isEnabled == true }
                    scenario.onActivity { requireNotNull(findDescription(route.view, "Find")).performClick() }
                    await(scenario) { findDescription(route.view, "Find in document")?.isShown == true }
                    val ime = 240
                    scenario.onActivity {
                        val insets = WindowInsetsCompat.Builder()
                            .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(0, 20, 0, 40))
                            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, ime))
                            .build()
                        ViewCompat.dispatchApplyWindowInsets(route.view, insets)
                    }
                    await(scenario) { findText(route.view)?.paddingBottom == ime }
                    scenario.onActivity {
                        val text = requireNotNull(findText(route.view))
                        assertEquals("Find must use the IME inset once, without the hidden dock runway", ime, text.paddingBottom)
                        assertTrue("The visible find bar keeps a top runway", text.paddingTop > 20)
                    }
                } finally {
                    scenario.onActivity { collector?.cancel(); route.dispose() }
                }
            }
        }
    }

    @Test fun emptyPagedFindKeepsTailThroughImeAndKeepsNewerScrollOnClose() =
        ReaderPersistenceTest().Fixture().use { fixture ->
            val file = File(fixture.context.root, "paged-find-insets.pdf").also { writeReaderPdf(it, pages = 3) }
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(file)) }
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                lateinit var pages: NativeReaderPages
                lateinit var host: FrameLayout
                lateinit var manager: LinearLayoutManager
                var collector: Job? = null
                var previousSoftInputMode = 0
                var observedInsets: WindowInsetsCompat? = null
                var phaseIme = 0
                var phaseSystemTop: Int? = null
                var phaseCutoutTop = 0
                var routeReady = false
                var hostReady = false
                fun settle() {
                    val frames = CountDownLatch(1)
                    scenario.onActivity { route.view.postOnAnimation { route.view.postOnAnimation { frames.countDown() } } }
                    assertTrue("Paged Find did not reach two frames", frames.await(5, TimeUnit.SECONDS))
                    await(scenario) {
                        assertNull(fixture.reader.error)
                        !pages.isLayoutRequested && !pages.hasPendingAdapterUpdates() && pages.scrollState == RecyclerView.SCROLL_STATE_IDLE
                    }
                }
                fun ime(value: Int) {
                    scenario.onActivity {
                        phaseIme = value
                        ViewCompat.dispatchApplyWindowInsets(host, requireNotNull(observedInsets))
                    }
                    settle()
                }
                fun slot(index: Int): Rect = Rect().also {
                    manager.getDecoratedBoundsWithMargins(requireNotNull(manager.findViewByPosition(index)), it)
                }
                fun counter() = (requireNotNull(findDescription(route.view, "Jump to page")) as TextView).text.toString()
                try {
                    scenario.onActivity { activity ->
                        activity.verifyTestDisplay()
                        previousSoftInputMode = activity.window.attributes.softInputMode
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                        routeReady = true
                        host = FrameLayout(activity).apply {
                            addView(route.view, FrameLayout.LayoutParams(activity.readerDp(320), activity.readerDp(600)))
                        }
                        hostReady = true
                        activity.window.setSoftInputMode((previousSoftInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST.inv()) or
                            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
                        // Author the initial system/cutout sequence, then pass those insets through
                        // unchanged for the original Find/IME checks. No physical bar/IME animation is qualified.
                        ViewCompat.setOnApplyWindowInsetsListener(host) { _, insets ->
                            observedInsets = insets
                            val builder = WindowInsetsCompat.Builder(insets)
                                .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, phaseIme))
                                .setVisible(WindowInsetsCompat.Type.ime(), phaseIme > 0)
                            phaseSystemTop?.let { top ->
                                val cutout = Insets.of(0, phaseCutoutTop, 0, 0)
                                builder.setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(0, top, 0, 0))
                                    .setInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars(),
                                        Insets.of(activity.readerDp(11), activity.readerDp(32), activity.readerDp(19), activity.readerDp(13)))
                                    .setVisible(WindowInsetsCompat.Type.systemBars(), top > 0)
                                    .setInsets(WindowInsetsCompat.Type.displayCutout(), cutout)
                                    .setInsetsIgnoringVisibility(WindowInsetsCompat.Type.displayCutout(), cutout)
                            }
                            builder.build()
                        }
                        activity.setContentView(host)
                        ViewCompat.requestApplyInsets(host)
                        collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(true) } }
                        route.bind(true)
                    }
                    await(scenario) {
                        observedInsets != null && !fixture.reader.loading && fixture.reader.info?.pageCount == 3 &&
                            nativeTestViews(route.view).filterIsInstance<NativeReaderPages>().any { it.width > 0 }
                    }
                    scenario.onActivity {
                        pages = nativeTestViews(route.view).filterIsInstance<NativeReaderPages>().single()
                        manager = pages.layoutManager as LinearLayoutManager
                        fixture.reader.goToPage(1)
                        fixture.reader.requestVisiblePages(0..2)
                    }
                    await(scenario) {
                        (0..2).all { index -> fixture.reader.pageImages[index] != null &&
                            fixture.reader.pageAspects[index]?.let { it.isFinite() && it > 0f } == true } &&
                            pages.pageGeometry(1) != null && manager.findViewByPosition(1) != null
                    }
                    settle()
                    fun headerBar(): View {
                        var view = requireNotNull(findDescription(route.view, "Home"))
                        while (view.parent !is NativeDocumentChrome) view = view.parent as View
                        return view
                    }
                    fun deliveredTop(top: Int, cutout: Int = 0) {
                        scenario.onActivity {
                            phaseSystemTop = top; phaseCutoutTop = cutout
                            ViewCompat.dispatchApplyWindowInsets(host, requireNotNull(observedInsets))
                        }
                        settle()
                    }
                    fun sourceAtProbe(): Pair<Float, Float> {
                        val child = requireNotNull(manager.findViewByPosition(1))
                        val geometry = requireNotNull(pages.pageGeometry(1))
                        val x = pages.paddingLeft + (pages.width - pages.paddingLeft - pages.paddingRight) / 2f
                        val y = pages.paddingTop + (pages.height - pages.paddingTop - pages.paddingBottom) / 3f
                        val visible = Rect()
                        assertTrue("The actual reading probe is visible", pages.getLocalVisibleRect(visible) && visible.contains(x.toInt(), y.toInt()))
                        val point = geometry.sourceAt(x - child.left, y - child.top)
                        assertTrue("The interior-page probe lies on its image", geometry.source.contains(point.x, point.y))
                        return point.x to point.y / geometry.fullHeight
                    }
                    deliveredTop(0)
                    var hiddenTop = 0
                    var stableBottom = 0
                    var retainedSource = 0f to 0f
                    var retainedAnchor = 0 to 0f
                    var retainedRevision = 0L
                    scenario.onActivity {
                        assertEquals("Hidden status maximum must not reserve a top band", 0, headerBar().top)
                        hiddenTop = pages.paddingTop; stableBottom = pages.paddingBottom
                        retainedSource = sourceAtProbe()
                        retainedAnchor = fixture.reader.anchorPage to fixture.reader.pageFraction
                        retainedRevision = fixture.reader.pagePositionRevision
                    }
                    // These are delivered insets, not a simulated transient system-bar overlay.
                    for ((topDp, cutoutDp) in listOf(24 to 0, 0 to 0, 0 to 19, 0 to 0)) {
                        var top = 0
                        var cutout = 0
                        scenario.onActivity { top = pages.context.readerDp(topDp); cutout = pages.context.readerDp(cutoutDp) }
                        deliveredTop(top, cutout)
                        scenario.onActivity {
                            assertEquals(maxOf(top, cutout), headerBar().top)
                            assertEquals(hiddenTop + maxOf(top, cutout), pages.paddingTop)
                            assertEquals(stableBottom, pages.paddingBottom)
                            val geometry = requireNotNull(pages.pageGeometry(1))
                            val actual = sourceAtProbe()
                            // Same two-screen-pixel rounding contract as PageAnchorRestorationTest.
                            assertEquals(retainedSource.first, actual.first, 2f / geometry.scale)
                            assertEquals(retainedSource.second, actual.second, 2f / (geometry.scale * geometry.fullHeight))
                            assertEquals(retainedAnchor, fixture.reader.anchorPage to fixture.reader.pageFraction)
                            assertEquals(retainedRevision, fixture.reader.pagePositionRevision)
                        }
                    }
                    scenario.onActivity {
                        // Restore the real device insets before the existing independent Find/IME assertions.
                        phaseSystemTop = null; phaseCutoutTop = 0
                        ViewCompat.dispatchApplyWindowInsets(host, requireNotNull(observedInsets))
                    }
                    settle()
                    scenario.onActivity {
                        fixture.reader.goToPage(2)
                        fixture.reader.requestVisiblePages(1..2)
                    }
                    await(scenario) {
                        (1..2).all { index -> fixture.reader.pageImages[index] != null &&
                            fixture.reader.pageAspects[index]?.let { it.isFinite() && it > 0f } == true } &&
                            manager.findViewByPosition(2) != null
                    }
                    settle()
                    scenario.onActivity {
                        if (pages.canScrollVertically(1)) assertTrue(pages.performAccessibilityAction(
                            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
                    }
                    settle()
                    lateinit var tail: Rect
                    var normalBottom = 0
                    var normalTop = 0
                    var originalCounter = ""
                    var originalRevision = 0L
                    var originalPose = app.smallthingz.alldoc.state.ViewportState()
                    scenario.onActivity {
                        assertFalse("Fixture must reach the actual document end", pages.canScrollVertically(1))
                        tail = slot(2)
                        assertEquals("Final slot must meet the usable bottom", pages.height - pages.paddingBottom, tail.bottom)
                        normalBottom = pages.paddingBottom; normalTop = pages.paddingTop
                        originalCounter = counter(); originalRevision = fixture.reader.pagePositionRevision
                        originalPose = fixture.reader.viewport
                        assertEquals("3 / 3", originalCounter)
                    }
                    for (navigate in listOf(false, true)) {
                        scenario.onActivity { assertTrue(requireNotNull(findDescription(route.view, "Find")).performClick()) }
                        await(scenario) { findDescription(route.view, "Find in document")?.isShown == true }
                        settle()
                        scenario.onActivity {
                            assertEquals("Empty Find must not remove the normal bottom floor before IME", normalBottom, pages.paddingBottom)
                            assertEquals("Fixture keeps the same leading runway", normalTop, pages.paddingTop)
                            assertEquals("Empty Find must not shift the last page before IME", tail, slot(2))
                            assertEquals(originalCounter, counter())
                        }
                        var imeHeight = 0
                        scenario.onActivity { imeHeight = normalBottom + pages.context.readerDp(96) }
                        ime(imeHeight)
                        var beforeScrollPage = 2
                        lateinit var beforeScrollSlot: Rect
                        scenario.onActivity {
                            assertEquals("A larger IME replaces the floor without a second dock inset", imeHeight, pages.paddingBottom)
                            assertEquals("Passive IME arrival must retain the placed page", tail, slot(2))
                            beforeScrollPage = manager.findFirstVisibleItemPosition()
                            beforeScrollSlot = slot(beforeScrollPage)
                            if (navigate) assertTrue(pages.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, null))
                        }
                        settle()
                        var retainedPage = 2
                        lateinit var retainedSlot: Rect
                        scenario.onActivity {
                            retainedPage = manager.findFirstVisibleItemPosition()
                            retainedSlot = slot(retainedPage)
                            if (navigate) assertTrue("The accepted scroll must move the visible anchor",
                                retainedPage != beforeScrollPage || retainedSlot != beforeScrollSlot)
                            assertTrue(requireNotNull(findDescription(route.view, "Close search")).performClick())
                        }
                        settle() // Close first, while the authored IME inset is still present.
                        ime(0)
                        scenario.onActivity {
                            assertEquals(normalBottom, pages.paddingBottom)
                            assertEquals(normalTop, pages.paddingTop)
                            assertEquals("Close must keep the latest placed anchor, not replay the opening tail", retainedSlot, slot(retainedPage))
                            assertEquals(originalRevision, fixture.reader.pagePositionRevision)
                            assertEquals(originalPose, fixture.reader.viewport)
                            if (!navigate) {
                                assertEquals(tail, slot(2))
                                assertEquals(originalCounter, counter())
                            }
                        }
                    }
                } finally {
                    scenario.onActivity { activity ->
                        try {
                            if (routeReady) findDescription(route.view, "Close search")?.takeIf { it.isShown }?.performClick()
                        } finally {
                            collector?.cancel()
                            try { if (routeReady) route.dispose() }
                            finally {
                                if (hostReady) {
                                    ViewCompat.setOnApplyWindowInsetsListener(host, null)
                                    activity.window.setSoftInputMode(previousSoftInputMode)
                                }
                            }
                        }
                    }
                }
            }
        }

    private fun findText(view: View): NativeReaderTextView? {
        if (view is NativeReaderTextView) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) findText(view.getChildAt(i))?.let { return it }
        return null
    }
    private fun findDescription(view: View, description: String): View? {
        if (view.contentDescription == description) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) findDescription(view.getChildAt(i), description)?.let { return it }
        return null
    }
    private fun await(scenario: ActivityScenario<ReaderTestActivity>, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (true) {
            var ready = false
            scenario.onActivity { ready = condition() }
            if (ready) return
            assertTrue("Text insets did not settle", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(25)
        }
    }
}
