package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Point
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.View
import android.widget.FrameLayout
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ActivityScenario
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.engine.PageRegion
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/** Crop/quarter-turn/search pixel cases live in NativePageDetailCompositionTest; this covers route ownership. */
class ReaderPageDetailCompositionTest {
    @Test fun temporarySearchKeepsPageOwnerAndDetailUntilOrdinaryModalTakesInput() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0, onCreate = { it.setAppearance(ThemeSettings(ReadingMode.ORIGINAL)) })
            val base = image(Color.BLUE)
            val first = image(Color.GREEN)
            val replacement = image(Color.YELLOW)
            val region = PageRegion(0f, 0f, 1f, 1f, 200, 200)
            fixture.act { model ->
                set(model, "info", ReaderModel::info, DocumentInfo("Retained detail fixture", "application/pdf", "pdf", 1, true, "FIXTURE"))
                set(model, "readerVisible", ReaderModel::readerVisible, true)
                set(model, "currentTitle", ReaderModel::currentTitle, "Retained detail fixture")
                set(model, "pageImages", ReaderModel::pageImages, mapOf(0 to ReaderPageImage(base)))
                set(model, "pageAspects", ReaderModel::pageAspects, mapOf(0 to 1f))
                set(model, "text", ReaderModel::text, "Owned searchable foreground")
                model.requestVisibleRegions(mapOf(0 to region))
                set(model, "pageDetails", ReaderModel::pageDetails, mapOf(0 to ReaderPageDetail(first, region)))
            }
            try {
                launchReaderTestActivity().use { scenario ->
                    lateinit var route: NativeReaderDocumentRoute
                    lateinit var pages: NativeReaderPages
                    lateinit var container: FrameLayout
                    var collector: Job? = null
                    var active = true
                    try {
                        scenario.onActivity { activity ->
                            route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                            container = FrameLayout(activity).apply {
                                addView(route.view, FrameLayout.LayoutParams(activity.readerDp(320), activity.readerDp(500)))
                            }
                            activity.setContentView(container)
                            collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(active) } }
                            route.bind(true)
                            pages = nativeTestViews(route.view).filterIsInstance<NativeReaderPages>().single()
                        }
                        await(scenario, "Initial detail page did not lay out") { pages.pageGeometry(0) != null && pages.isShown }
                        frames(scenario)
                        assertPageColor(scenario, pages, Color.GREEN)
                        var initialHeight = 0
                        scenario.onActivity {
                            initialHeight = pages.height
                            assertSame(first, fixture.reader.pageDetails.getValue(0).bitmap)
                            assertTrue(requireNotNull(action(route.view, "Find")).performClick())
                        }
                        await(scenario, "Find did not own the native text foreground") {
                            fixture.reader.textMode && !pages.isShown && nativeTestViews(route.view)
                                .filterIsInstance<NativeReaderTextView>().any { it.isShown && it.childCount > 0 }
                        }
                        scenario.onActivity {
                            assertFalse("Retained page must not remain visible under Find", pages.isShown)
                            assertFalse("Retained page must not remain in the active accessibility tree",
                                pages.createAccessibilityNodeInfo().isVisibleToUser)
                            assertSame("Temporary Find must retain the current detail", first, fixture.reader.pageDetails.getValue(0).bitmap)
                            assertFalse(first.isRecycled)
                            route.view.layoutParams = FrameLayout.LayoutParams(route.view.context.readerDp(320), route.view.context.readerDp(300))
                            set(fixture.reader, "pageDetails", ReaderModel::pageDetails, mapOf(0 to ReaderPageDetail(replacement, region)))
                            route.bind(true)
                        }
                        await(scenario, "Foreground did not adopt its shorter viewport") {
                            route.view.height == route.view.context.readerDp(300)
                        }
                        frames(scenario)
                        scenario.onActivity {
                            assertEquals("Retained search pages keep their last painted constraints", initialHeight, pages.height)
                            assertSame("A new retained detail must survive search updates", replacement, fixture.reader.pageDetails.getValue(0).bitmap)
                            assertFalse(pages.isShown)
                            val text = nativeTestViews(route.view).filterIsInstance<NativeReaderTextView>().single { it.isShown }
                            assertTrue(text.createAccessibilityNodeInfo().isVisibleToUser)
                            route.closeSearch()
                        }
                        await(scenario, "Closing Find did not restore pages") {
                            !fixture.reader.textMode && pages.isShown && pages.alpha == 1f && pages.pageGeometry(0) != null &&
                                pages.height > pages.paddingTop + pages.paddingBottom
                        }
                        frames(scenario)
                        scenario.onActivity {
                            assertSame("Return must reuse the same native page owner", pages,
                                nativeTestViews(route.view).filterIsInstance<NativeReaderPages>().single())
                            assertSame("Return must not discard detail before pages regain input", replacement,
                                fixture.reader.pageDetails.getValue(0).bitmap)
                        }
                        assertPageColor(scenario, pages, Color.YELLOW)
                        scenario.onActivity { assertTrue(requireNotNull(action(route.view, "Find")).performClick()) }
                        await(scenario, "Second Find did not own input") { fixture.reader.textMode && !pages.isShown }
                        scenario.onActivity {
                            active = false
                            route.bind(false)
                            route.closeSearch()
                        }
                        await(scenario, "Ordinary modal input loss did not release temporary detail retention") {
                            !fixture.reader.textMode && fixture.reader.pageDetails.isEmpty()
                        }
                        scenario.onActivity {
                            assertSame("Modal ownership must not recreate the page owner", pages,
                                nativeTestViews(route.view).filterIsInstance<NativeReaderPages>().single())
                        }
                    } finally { scenario.onActivity { collector?.cancel(); route.dispose() } }
                }
            } finally { replacement.recycle(); first.recycle(); base.recycle() }
        }
    }

    private fun image(color: Int) = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
    private fun action(root: View, label: String): View? = nativeTestViews(root).firstOrNull {
        it.isShown && it.contentDescription?.toString() == label && it.isClickable
    }
    @Suppress("UNCHECKED_CAST")
    private fun set(model: ReaderModel, name: String, property: KProperty<*>, value: Any?) {
        val delegate = ReaderModel::class.java.getDeclaredField("${name}\$delegate").apply { isAccessible = true }
            .get(model) as ReadWriteProperty<Any?, Any?>
        delegate.setValue(model, property, value)
    }
    private fun assertPageColor(scenario: ActivityScenario<ReaderTestActivity>, pages: NativeReaderPages, color: Int) {
        var point = Point()
        scenario.onActivity {
            val page = requireNotNull(pages.findViewHolderForAdapterPosition(0)).itemView
            val at = IntArray(2).also(page::getLocationInWindow)
            val viewport = IntArray(2).also(pages::getLocationInWindow)
            val top = maxOf(at[1], viewport[1] + pages.paddingTop)
            val bottom = minOf(at[1] + page.height, viewport[1] + pages.height - pages.paddingBottom)
            assertTrue("The owned page must expose readable pixels clear of chrome", bottom > top)
            point = Point(at[0] + page.width / 2, (top + bottom) / 2)
        }
        val painted = capture(scenario)
        try { assertEquals("The currently owned detail must paint the page", color, painted.getPixel(point.x, point.y)) }
        finally { painted.recycle() }
    }
    private fun frames(scenario: ActivityScenario<ReaderTestActivity>) {
        val done = CountDownLatch(1)
        scenario.onActivity { activity ->
            val decor = activity.window.decorView
            decor.postOnAnimation(object : Runnable {
                var count = 0
                override fun run() { if (++count == 3) done.countDown() else decor.postOnAnimation(this) }
            })
        }
        assertTrue("Owned frames did not settle", done.await(2, TimeUnit.SECONDS))
    }
    private fun capture(scenario: ActivityScenario<ReaderTestActivity>): Bitmap {
        frames(scenario)
        lateinit var bitmap: Bitmap
        val done = CountDownLatch(1)
        val status = AtomicInteger(PixelCopy.ERROR_UNKNOWN)
        scenario.onActivity { activity ->
            activity.verifyTestDisplay()
            val decor = activity.window.decorView
            assertTrue("Capture only the focused owned window", decor.isAttachedToWindow && decor.hasWindowFocus())
            bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
            PixelCopy.request(activity.window, bitmap, { status.set(it); done.countDown() }, Handler(Looper.getMainLooper()))
        }
        try { assertTrue("Owned PixelCopy timed out", done.await(2, TimeUnit.SECONDS)); assertEquals(PixelCopy.SUCCESS, status.get()); return bitmap }
        catch (failure: Throwable) { bitmap.recycle(); throw failure }
    }
    private fun await(scenario: ActivityScenario<ReaderTestActivity>, message: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 8_000
        while (true) {
            var ready = false
            scenario.onActivity { ready = condition() }
            if (ready) return
            assertTrue(message, SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(20)
        }
    }
}
