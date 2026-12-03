package app.smallthingz.alldoc.ui

import android.graphics.Color
import android.os.SystemClock
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.state.DocumentMetadata
import app.smallthingz.alldoc.state.DocumentState
import app.smallthingz.alldoc.state.StoredDocument
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReaderRecentHistoryTest {
    private val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
        Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)

    @Test fun currentCardWithoutHistoryReportsPaintedDemandAndRetiresOnExit() {
        val hash = "a".repeat(64)
        val window = AtomicReference<Pair<List<StoredDocument>, List<String>>>(emptyList<StoredDocument>() to emptyList())
        val requests = AtomicInteger()
        launchReaderTestActivity().use { scenario ->
            lateinit var home: NativeReaderHome
            val state = NativeReaderHomeState(currentTitle = "Current without history.pdf", currentHash = hash, colors = colors)
            fun mount() = scenario.onActivity { activity ->
                home = NativeReaderHome(activity).apply {
                    onRecentVisible = { documents, hashes -> window.set(documents to hashes) }
                    onPreviewRequest = { value ->
                        assertEquals(hash, value)
                        assertEquals(emptyList<StoredDocument>(), window.get().first)
                        assertEquals(listOf(hash), window.get().second)
                        requests.incrementAndGet()
                    }
                    render(state)
                }
                val density = activity.resources.displayMetrics.density
                activity.setContentView(FrameLayout(activity).apply {
                    addView(home, FrameLayout.LayoutParams((320 * density).toInt(), (300 * density).toInt()))
                })
            }
            mount()
            await { window.get().second == listOf(hash) && requests.get() == 1 }
            scenario.onActivity { home.render(state.copy(active = false)) }
            await { window.get().first.isEmpty() && window.get().second.isEmpty() }
            scenario.onActivity { home.render(state) }
            await { window.get().second == listOf(hash) && requests.get() == 2 }
            scenario.onActivity { home.release(); (home.parent as ViewGroup).removeView(home) }
            await { window.get().first.isEmpty() && window.get().second.isEmpty() }
            mount()
            await { window.get().second == listOf(hash) && requests.get() == 3 }
            scenario.onActivity { home.release() }
        }
    }

    @Test fun olderRecentsOpenAndOnlyViewportRowsRequestPreviews() {
        val history = (1..12).map { number -> StoredDocument(number.toString(16).padStart(64, '0'),
            DocumentMetadata("Recent $number.pdf", "application/pdf", 100), DocumentState(), number.toLong()) }
        val current = history[5]
        val visible = AtomicReference<List<StoredDocument>>(emptyList())
        val opened = AtomicReference<String?>()
        val resumed = AtomicInteger()
        val requests = mutableListOf<Pair<String, Set<String>>>()
        launchReaderTestActivity().use { scenario ->
            lateinit var home: NativeReaderHome
            val state = NativeReaderHomeState(recent = history, currentTitle = current.title, currentHash = current.hash, colors = colors)
            scenario.onActivity { activity ->
                home = NativeReaderHome(activity).apply {
                    onResume = { resumed.incrementAndGet() }
                    onRecent = opened::set
                    onRecentVisible = { documents, _ -> visible.set(documents) }
                    onPreviewRequest = { hash -> requests += hash to visible.get().map { it.hash }.toSet() }
                    render(state)
                }
                val density = activity.resources.displayMetrics.density
                activity.setContentView(FrameLayout(activity).apply {
                    addView(home, FrameLayout.LayoutParams((320 * density).toInt(), (300 * density).toInt()))
                })
            }
            fun row(title: String): android.view.View? {
                var result: android.view.View? = null
                scenario.onActivity { result = it.nativeHomeRow(title, false) }
                return result
            }
            fun scrollTo(index: Int) = scenario.onActivity { activity ->
                requireNotNull(activity.nativeHomeCollection(false)).scrollToPosition(index)
            }
            await { row(current.title) != null && visible.get().firstOrNull()?.hash == current.hash }
            assertTrue("The viewport must not enqueue all twelve documents", visible.get().size in 1..4)
            scenario.onActivity { assertTrue(requireNotNull(it.nativeHomeRow(current.title, false)).performClick()) }
            assertEquals(1, resumed.get())
            assertNull(opened.get())
            scenario.onActivity { activity ->
                val collection = requireNotNull(activity.nativeHomeCollection(false))
                // Adapter positions include the Continue reading and Recent documents headers.
                val target = collection.committedItems.withIndex().filter { (_, item) ->
                    item.kind == NativeHomeKind.RECENT && item.key == history.last().hash
                }.single()
                assertEquals(history.last().title, target.value.title)
                collection.scrollToPosition(target.index)
            }
            await { row(history.last().title) != null && visible.get().any { it.hash == history.last().hash } }
            assertFalse("The old featured row is not a visible recovery candidate", visible.get().any { it.hash == current.hash })
            scenario.onActivity { assertTrue(requireNotNull(it.nativeHomeRow(history.last().title, false)).performClick()) }
            assertEquals(history.last().hash, opened.get())
            scenario.onActivity {
                assertTrue("Prefetched/offscreen rows must not request covers", requests.all { (hash, window) -> hash in window })
                assertTrue(requests.any { it.first == history.last().hash })
                home.render(state.copy(active = false))
            }
            await { visible.get().isEmpty() }
            scenario.onActivity { home.render(state) }
            await { visible.get().any { it.hash == history.last().hash } }
            scrollTo(0)
            await { row(current.title) != null && visible.get().firstOrNull()?.hash == current.hash }
            scenario.onActivity { activity ->
                val collection = requireNotNull(activity.nativeHomeCollection(false))
                val count = (0 until collection.childCount).map(collection::getChildAt)
                    .count { it.tooltipText?.toString() == current.title }
                assertEquals("The current document must not be duplicated in Recents", 1, count)
                home.release()
            }
        }
    }

    private fun await(ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (!ready()) {
            assertTrue("Native recent history did not settle", SystemClock.uptimeMillis() < deadline)
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            SystemClock.sleep(16)
        }
    }
}
