package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.state.ViewportState
import app.smallthingz.alldoc.theme.ThemeSettings
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeColdDetachedPagesTest {
    private val palette = NativeReaderPalette(false, -1, -1, -1, Color.BLACK, Color.GRAY, Color.BLUE)
    private val appearance = ThemeSettings()

    private class Probe {
        var allowed = false
        var emptyDemandCalls = 0
        val visible = mutableListOf<Pair<Long, IntRange>>()
        val callbacks = NativeReaderPagesCallbacks(
            allowed = { allowed }, visiblePages = { id, range -> visible.add(id to range) },
            position = { _, _, _ -> }, viewport = { _, _ -> }, gestureEnd = {},
            zoomAnimation = { _, _ -> }, currentPage = { _, _ -> }, navigationSettled = {},
            scrollDirection = { _, _ -> }, tap = {}, revealControls = { false },
            retryPage = { _, _ -> }, readText = null, requestPageText = { _, _ -> },
            selectPageText = null, visibleRegions = { _, regions ->
                if (regions.isEmpty()) emptyDemandCalls++
            })
    }

    private fun cold() = NativeReaderPagesState(
        identity = 70101L, count = 0, page = 0, fraction = 0f,
        viewport = ViewportState(), positionRevision = 0L,
        images = linkedMapOf(), aspects = linkedMapOf(), details = linkedMapOf(), text = linkedMapOf(),
        failedPages = emptySet(), searchHighlight = null, horizontal = false, active = false,
        accessiblePageText = false, retainInactiveRegions = false, paper = Color.WHITE,
        leadingInset = 0, trailingInset = 0, selectionInsets = ReaderSelectionToolbarInsets(),
        slideGeometryRevisions = linkedMapOf())

    private fun field(pages: NativeReaderPages, name: String): Any? =
        NativeReaderPages::class.java.getDeclaredField(name).apply { isAccessible = true }.get(pages)

    @Test fun coldReuseKeepsFirstSnapshotButPreservesWakeAndReferentialChanges() {
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                val probe = Probe()
                val pages = NativeReaderPages(activity, probe.callbacks)
                try {
                    var value = cold()
                    var colors = palette
                    var settings = appearance
                    pages.bindFromRoute(value, colors, settings, allowDetachedReuse = true)
                    assertSame(value, field(pages, "state"))
                    val placement = field(pages, "pendingPlacement")
                    val tail = field(pages, "coldBindTail")
                    assertNotNull("Zero-size cold placement must stay pending", placement)
                    assertNotNull(tail)
                    val wakes = probe.emptyDemandCalls
                    repeat(8) {
                        val equalButDistinct = value.copy()
                        assertNotSame(value, equalButDistinct)
                        pages.bindFromRoute(equalButDistinct, colors, settings, allowDetachedReuse = true)
                        // Original full bind installs equalButDistinct: this distinguishes a real hit.
                        assertSame(value, field(pages, "state"))
                        assertSame(placement, field(pages, "pendingPlacement"))
                        assertSame("Reuse must not enqueue another bind tail", tail, field(pages, "coldBindTail"))
                        assertEquals(wakes + it + 1, probe.emptyDemandCalls)
                    }
                    fun mustBind(next: NativeReaderPagesState, eligible: Boolean = true) {
                        val beforeWake = probe.emptyDemandCalls
                        val beforeTail = field(pages, "coldBindTail")
                        pages.bindFromRoute(next, colors, settings, allowDetachedReuse = eligible)
                        assertSame("Changed inputs must install the new snapshot", next, field(pages, "state"))
                        assertEquals(beforeWake + 1, probe.emptyDemandCalls)
                        if (eligible) assertNotSame(beforeTail, field(pages, "coldBindTail"))
                        value = next
                    }
                    // Structurally equal maps must still execute the original referential branches.
                    mustBind(value.copy(images = LinkedHashMap(value.images)))
                    mustBind(value.copy(details = LinkedHashMap(value.details)))
                    mustBind(value.copy(text = LinkedHashMap(value.text)))
                    mustBind(value.copy(slideGeometryRevisions = LinkedHashMap(value.slideGeometryRevisions)))
                    mustBind(value.copy(viewport = value.viewport.copy(zoom = 1.25f)))
                    mustBind(value.copy(text = linkedMapOf(0 to PageText("Changed authored text", emptyList()))))
                    mustBind(value.copy(selectionInsets = ReaderSelectionToolbarInsets(1, 2, 3, 4)))
                    colors = colors.copy(dark = true)
                    mustBind(value.copy())
                    settings = settings.copy(paperRoughness = settings.paperRoughness + 1)
                    mustBind(value.copy())
                    mustBind(value.copy(identity = value.identity + 1))
                    mustBind(value.copy(), eligible = false)
                    assertNull("Outside the eligible route, do not own its ordinary posted tail", field(pages, "coldBindTail"))
                } finally { pages.dispose() }
            }
        }
    }

    @Test fun trackedTailDeliversOnAttachButCannotPublishAfterDetachOrReplacement() {
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                for (deliverWhileAttached in listOf(false, true)) {
                    val probe = Probe()
                    val pages = NativeReaderPages(activity, probe.callbacks)
                    val root = FrameLayout(activity)
                    try {
                        // Positive fraction makes publishVisible's pending-placement demand observable
                        // even before the first layout; this is not a no-op callback oracle.
                        val value = cold().copy(count = 2, page = 1, fraction = .25f)
                        pages.bindFromRoute(value, palette, appearance, allowDetachedReuse = true)
                        val oldTail = field(pages, "coldBindTail") as Runnable
                        activity.setContentView(root)
                        root.addView(pages, FrameLayout.LayoutParams(240, 320))
                        assertTrue(pages.isAttachedToWindow)
                        val before = probe.visible.size
                        if (deliverWhileAttached) {
                            oldTail.run()
                            assertEquals(before + 1, probe.visible.size)
                            assertEquals(value.identity to (1..1), probe.visible.last())
                        }
                        root.removeView(pages)
                        val afterDetach = probe.visible.size
                        oldTail.run() // Simulate a queued delivery which lost removeCallbacks' race.
                        assertEquals("Detached generation must not publish", afterDetach, probe.visible.size)
                        assertNull(field(pages, "coldBindTail"))
                        val equal = value.copy()
                        pages.bindFromRoute(equal, palette, appearance, allowDetachedReuse = true)
                        assertSame("Previously attached pages never take the cold shortcut", equal, field(pages, "state"))
                    } finally { root.removeView(pages); pages.dispose() }
                }
            }
        }
    }

    @Test fun pageReentryBindsRestoredPoseAndRetiresTheOldColdTail() {
        val bitmap = Bitmap.createBitmap(16, 24, Bitmap.Config.ARGB_8888)
        try {
            launchReaderTestActivity().use { scenario ->
                val probe = Probe()
                lateinit var pages: NativeReaderPages
                lateinit var root: FrameLayout
                lateinit var live: NativeReaderPagesState
                lateinit var retiredTail: Runnable
                var ownedPages: NativeReaderPages? = null
                var ownedRoot: FrameLayout? = null
                try {
                    scenario.onActivity { activity ->
                        pages = NativeReaderPages(activity, probe.callbacks).also { ownedPages = it }
                        val value = cold()
                        pages.bindFromRoute(value, palette, appearance, allowDetachedReuse = true)
                        retiredTail = field(pages, "coldBindTail") as Runnable
                        root = FrameLayout(activity).also { ownedRoot = it }
                        activity.setContentView(root)
                        root.addView(pages, FrameLayout.LayoutParams(320, 480))
                        probe.allowed = true
                        live = value.copy(count = 3, page = 1, horizontal = true, active = true,
                            positionRevision = 1L, images = (0..2).associateWith { ReaderPageImage(bitmap) },
                            aspects = (0..2).associateWith { 1.5f })
                        pages.bindFromRoute(live, palette, appearance, allowDetachedReuse = false)
                        assertSame(live, field(pages, "state"))
                    }
                    val deadline = SystemClock.uptimeMillis() + 5_000
                    var aligned = false
                    while (!aligned && SystemClock.uptimeMillis() < deadline) {
                        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                        scenario.onActivity {
                            val view = (pages.layoutManager as LinearLayoutManager).findViewByPosition(1)
                            aligned = view != null && view.left == 0 && view.width == pages.width && pages.width > 0
                        }
                        if (!aligned) SystemClock.sleep(16)
                    }
                    assertTrue("Re-entry must settle on restored page 1, not default page 0", aligned)
                    scenario.onActivity {
                        assertTrue("Current bind/layout must still publish visible demand", probe.visible.any { it.first == live.identity && 1 in it.second })
                        // Run after real layout: before layout, fraction=0 can fall through to
                        // NO_POSITION and hide an incorrectly delivered stale callback.
                        assertSame(live, field(pages, "state"))
                        val visibleBeforeStale = probe.visible.size
                        retiredTail.run()
                        assertEquals("Replaced tail must not publish against the laid-out live state",
                            visibleBeforeStale, probe.visible.size)
                        // Positive control at the same layout/state proves publication is observable.
                        NativeReaderPages::class.java.getDeclaredMethod("publishVisible").apply {
                            isAccessible = true
                        }.invoke(pages)
                        assertEquals("A live publication must emit exactly one demand here",
                            visibleBeforeStale + 1, probe.visible.size)
                        assertEquals(live.identity, probe.visible.last().first)
                        assertTrue(1 in probe.visible.last().second)
                        val inactive = live.copy(active = false)
                        val before = probe.emptyDemandCalls
                        pages.bindFromRoute(inactive, palette, appearance, allowDetachedReuse = false)
                        assertEquals(before + 1, probe.emptyDemandCalls)
                        root.removeView(pages)
                        val distinct = inactive.copy()
                        pages.bindFromRoute(distinct, palette, appearance, allowDetachedReuse = true)
                        assertSame("Retired live page history must not reuse a cold memo", distinct, field(pages, "state"))
                    }
                } finally {
                    scenario.onActivity { ownedPages?.let { owned -> ownedRoot?.removeView(owned); owned.dispose() } }
                }
            }
        } finally { bitmap.recycle() }
    }
}
