package app.smallthingz.alldoc.ui

import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.graphics.Insets
import androidx.core.view.DisplayCutoutCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.TextPosition
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import kotlin.math.ceil
import kotlin.math.floor

/** Measures the real native route's glyphs and chrome; no device accessibility settings are changed. */
class ReaderTextChromeRunwayTest {
    @get:org.junit.Rule val caseDeadline = ReaderNativePortDeadline()
    @Test fun textEdgesStayReachableAcrossChromeCutoutAndImeRunwayChanges() {
        val supplied = InstrumentationRegistry.getArguments().getString("alldocDeadlineElapsedMs")?.let {
            requireNotNull(it.toLongOrNull()) { "alldocDeadlineElapsedMs must be an elapsed-time deadline" }
        }
        val deadline = supplied ?: Long.MAX_VALUE
        val first = "FIRST readable line"
        val last = "LAST readable line"
        val source = (listOf(first) + (0 until 160).map { "Body paragraph $it" } + last)
            .joinToString("\n\n")
        ReaderPersistenceTest().Fixture().use { fixture ->
            val file = File(fixture.context.root, "native-chrome-runway.md").apply { writeText(source) }
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(file), mimeHint = "text/markdown") }
            await(deadline, "opened continuous Markdown with prepared text") {
                var ready = false
                fixture.act {
                    assertNull(it.error)
                    ready = !it.loading && it.info?.let { info ->
                        info.continuous && info.textAvailable && !info.supportsPageSearch
                    } == true && !it.textLoading && it.text != null
                }
                ready
            }
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                lateinit var text: NativeReaderTextView
                lateinit var chrome: NativeDocumentChrome
                var collector: Job? = null
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                        activity.setContentView(route.view)
                        collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(true) } }
                        route.bind(true)
                    }
                    awaitMain(scenario, deadline, "native text and measured chrome") {
                        val currentText = descendants(route.view).filterIsInstance<NativeReaderTextView>().singleOrNull()
                            ?: return@awaitMain false
                        text = currentText
                        chrome = descendants(route.view).filterIsInstance<NativeDocumentChrome>().single()
                        text.isShown && text.width > 0 && chrome.width > 0 && markerBounds(text, first) != null
                    }
                    val statusTop = 28
                    val navigationBottom = 40
                    val cutoutTop = 12
                    val cutoutBottom = 16
                    val ime = 240
                    fun applyInsets(imeBottom: Int = 0, statusVisible: Boolean = true, cutout: Boolean = false,
                        captionTop: Int = 0, captionVisible: Boolean = true) =
                        scenario.onActivity {
                            val status = WindowInsetsCompat.Type.statusBars()
                            val navigation = WindowInsetsCompat.Type.navigationBars()
                            val keyboard = WindowInsetsCompat.Type.ime()
                            val statusInsets = Insets.of(0, statusTop, 0, 0)
                            val builder = WindowInsetsCompat.Builder()
                                .setInsets(status, if (statusVisible) statusInsets else Insets.NONE)
                                .setInsetsIgnoringVisibility(status, statusInsets)
                                .setVisible(status, statusVisible)
                                .setInsets(navigation, Insets.of(0, 0, 0, navigationBottom))
                                .setInsetsIgnoringVisibility(navigation, Insets.of(0, 0, 0, navigationBottom))
                                .setVisible(navigation, true)
                                .setInsets(keyboard, Insets.of(0, 0, 0, imeBottom))
                                .setVisible(keyboard, imeBottom > 0)
                            if (captionTop > 0) {
                                val caption = WindowInsetsCompat.Type.captionBar()
                                val area = Insets.of(0, captionTop, 0, 0)
                                builder.setInsetsIgnoringVisibility(caption, area)
                                    .setInsets(caption, if (captionVisible) area else Insets.NONE)
                                    .setVisible(caption, captionVisible)
                            }
                            if (cutout) {
                                val type = WindowInsetsCompat.Type.displayCutout()
                                val safe = Insets.of(0, cutoutTop, 0, cutoutBottom)
                                builder.setInsets(type, safe).setInsetsIgnoringVisibility(type, safe).setVisible(type, true)
                                val x = route.view.width / 2
                                val height = route.view.height
                                builder.setDisplayCutout(DisplayCutoutCompat(Rect(0, cutoutTop, 0, cutoutBottom),
                                    listOf(Rect(x - 8, 0, x + 8, cutoutTop),
                                        Rect(x - 8, height - cutoutBottom, x + 8, height))))
                            }
                            ViewCompat.dispatchApplyWindowInsets(route.view, builder.build())
                        }
                    fun settled(marker: String, atStart: Boolean, top: () -> Int, bottom: () -> Int): Probe {
                        var observed: Probe? = null
                        var stable = 0
                        awaitMain(scenario, deadline, "uncovered $marker ink at the reading edge") {
                            val expectedTop = top()
                            val expectedBottom = bottom()
                            val viewport = screenBounds(text)
                            val ink = markerBounds(text, marker)
                            val edgeReached = if (atStart) !text.canScrollVertically(-1) && text.canScrollVertically(1)
                                else text.canScrollVertically(-1) && !text.canScrollVertically(1)
                            val next = if (!text.isLayoutRequested && edgeReached && text.paddingTop == expectedTop &&
                                text.paddingBottom == expectedBottom && ink != null && viewport.contains(ink) &&
                                ink.top >= viewport.top + expectedTop && ink.bottom <= viewport.bottom - expectedBottom)
                                Probe(ink, viewport, fixture.reader.textPosition) else null
                            stable = if (next != null && next == observed) stable + 1 else 0
                            observed = next
                            stable >= 2
                        }
                        return requireNotNull(observed)
                    }
                    fun toggle(shown: Boolean) = scenario.onActivity {
                        chrome.toggleFromDocumentTap(fixture.reader.documentId)
                        val saved = Bundle().also(chrome::saveState)
                        assertEquals(shown, saved.getBoolean("readerChromeShown"))
                        assertEquals(shown, requireNotNull(nativeTestViews(chrome).firstOrNull {
                            it.contentDescription?.toString() == "Home"
                        }).isShown)
                    }
                    fun shownTop(safe: Int) = safe +
                        maxOf(text.context.readerDp(64), chrome.occupiedHeaderHeight + text.context.readerDp(8))
                    fun shownBottom() = navigationBottom +
                        maxOf(text.context.readerDp(72), chrome.occupiedDockHeight + text.context.readerDp(8))

                    applyInsets()
                    val start = settled(first, true, { shownTop(statusTop) }, ::shownBottom)
                    assertEquals(0, start.anchor.offset)
                    toggle(false)
                    val hiddenStart = settled(first, true, { 0 }, { 0 })
                    assertEquals(start.viewport, hiddenStart.viewport)
                    assertEquals(start.anchor, hiddenStart.anchor)
                    assertTrue("Hidden chrome must reclaim space above the first ink", hiddenStart.ink.top < start.ink.top)

                    applyInsets(cutout = true)
                    val cutoutStart = settled(first, true, { cutoutTop }, { cutoutBottom })
                    assertEquals(start.anchor, cutoutStart.anchor)
                    if (android.os.Build.VERSION.SDK_INT >= 30) {
                        // This caption covers the entire first marker at its previous position.
                        val captionTop = cutoutStart.ink.bottom - cutoutStart.viewport.top + 1
                        applyInsets(cutout = true, captionTop = captionTop)
                        val captionStart = settled(first, true, { captionTop }, { cutoutBottom })
                        assertEquals(cutoutStart.anchor, captionStart.anchor)
                        assertEquals(cutoutStart.viewport, captionStart.viewport)
                        assertEquals(cutoutStart.ink.width(), captionStart.ink.width())
                        assertEquals(cutoutStart.ink.height(), captionStart.ink.height())
                        applyInsets(cutout = true, captionTop = captionTop, captionVisible = false)
                        assertEquals(cutoutStart, settled(first, true, { cutoutTop }, { cutoutBottom }))
                    }
                    applyInsets(imeBottom = ime, statusVisible = false, cutout = true)
                    val hiddenImeStart = settled(first, true, { cutoutTop }, { ime })
                    assertEquals(cutoutStart.viewport, hiddenImeStart.viewport)
                    assertEquals(cutoutStart.ink, hiddenImeStart.ink)
                    applyInsets(statusVisible = false, cutout = true)
                    settled(first, true, { cutoutTop }, { cutoutBottom })
                    toggle(true)
                    val shownStart = settled(first, true, { shownTop(cutoutTop) }, ::shownBottom)
                    assertEquals(start.anchor, shownStart.anchor)
                    assertEquals(start.viewport, shownStart.viewport)

                    scenario.onActivity { text.scrollBy(0, 1_000_000) }
                    val end = settled(last, false, { shownTop(cutoutTop) }, ::shownBottom)
                    assertTrue("The terminal viewport must have advanced through the document", end.anchor.offset > start.anchor.offset)
                    toggle(false)
                    val hiddenEnd = settled(last, false, { cutoutTop }, { cutoutBottom })
                    assertTrue("The terminal ink must move into the reclaimed runway", hiddenEnd.ink.bottom > end.ink.bottom)
                    toggle(true)
                    val revealedEnd = settled(last, false, { shownTop(cutoutTop) }, ::shownBottom)
                    assertEquals(end.viewport, revealedEnd.viewport)
                    assertTrue("The revealed dock must clear the terminal ink",
                        revealedEnd.ink.bottom < hiddenEnd.ink.bottom)
                    assertTrue(revealedEnd.anchor.offset > start.anchor.offset)
                    assertEquals(end.anchor.zoom, revealedEnd.anchor.zoom, 0f)

                    scenario.onActivity {
                        val find = descendants(chrome).first { it.contentDescription?.toString() == "Find" }
                        assertTrue(find.isShown && find.isEnabled)
                        assertTrue(find.performClick())
                    }
                    awaitMain(scenario, deadline, "native search controls") {
                        descendants(chrome).filterIsInstance<NativeReaderFindBar>().single().isShown
                    }
                    scenario.onActivity { descendants(chrome).filterIsInstance<NativeReaderFindBar>().single().hideKeyboard() }
                    applyInsets(imeBottom = ime, cutout = true)
                    awaitMain(scenario, deadline, "one injected IME inset and the measured Find header") {
                        text.paddingBottom == ime && text.paddingTop == shownTop(statusTop) && !text.isLayoutRequested
                    }
                    scenario.onActivity { text.scrollBy(0, 1_000_000) }
                    val searchEnd = settled(last, false, { shownTop(statusTop) }, { ime })
                    scenario.onActivity { text.scrollBy(0, -1_000_000) }
                    val searchStart = settled(first, true, { shownTop(statusTop) }, { ime })
                    assertEquals(end.viewport, searchEnd.viewport)
                    assertEquals(start.viewport, searchStart.viewport)
                } finally {
                    scenario.onActivity { collector?.cancel(); route.dispose() }
                }
            }
        }
    }

    private data class Probe(val ink: Rect, val viewport: Rect, val anchor: TextPosition)

    private fun descendants(root: View): List<View> = buildList {
        add(root)
        if (root is ViewGroup) for (index in 0 until root.childCount) addAll(descendants(root.getChildAt(index)))
    }

    private fun screenBounds(view: View): Rect {
        val location = IntArray(2).also(view::getLocationOnScreen)
        return Rect(location[0], location[1], location[0] + view.width, location[1] + view.height)
    }

    private fun markerBounds(view: ViewGroup, marker: String): Rect? {
        for (row in descendants(view).filterIsInstance<TextView>()) {
            if (!row.isShown) continue
            val start = row.text.toString().indexOf(marker)
            val layout = row.layout ?: continue
            if (start < 0) continue
            val line = layout.getLineForOffset(start)
            if (start + marker.length > layout.getLineEnd(line)) continue
            val location = screenBounds(row)
            val ink = Rect()
            layout.paint.getTextBounds(marker, 0, marker.length, ink)
            val x = location.left + row.totalPaddingLeft - row.scrollX + layout.getPrimaryHorizontal(start)
            val baseline = location.top + row.totalPaddingTop - row.scrollY + layout.getLineBaseline(line)
            val bounds = Rect(floor(x + ink.left).toInt(), baseline + ink.top,
                ceil(x + ink.right).toInt(), baseline + ink.bottom)
            val visible = Rect()
            if (row.getLocalVisibleRect(visible)) {
                visible.offset(location.left, location.top)
                if (!bounds.isEmpty && visible.contains(bounds)) return bounds
            }
        }
        return null
    }

    private fun awaitMain(scenario: ActivityScenario<ReaderTestActivity>, deadline: Long, label: String, condition: () -> Boolean) =
        await(deadline, label) { var ready = false; scenario.onActivity { ready = condition() }; ready }

    private fun await(deadline: Long, label: String, condition: () -> Boolean) {
        val end = minOf(deadline, caseDeadline.conditionDeadline())
        while (true) {
            assertTrue("Timed out waiting for $label", SystemClock.elapsedRealtime() < end)
            val ready = condition()
            assertTrue("Timed out waiting for $label", SystemClock.elapsedRealtime() < end)
            if (ready) return
            SystemClock.sleep(20)
        }
    }
}
