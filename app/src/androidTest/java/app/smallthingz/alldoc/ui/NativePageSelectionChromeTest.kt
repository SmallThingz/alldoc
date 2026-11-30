package app.smallthingz.alldoc.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.TextBox
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

@SdkSuppress(minSdkVersion = 29)
class NativePageSelectionChromeTest {
    @Test fun selectedPageActionsAvoidHeaderAndDockThroughResize() = ReaderPersistenceTest().Fixture().use { fixture ->
        fixture.launch(width = 0)
        val bitmap = Bitmap.createBitmap(400, 1600, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        fixture.act { model ->
            set(model, "info", ReaderModel::info, DocumentInfo("Selection chrome fixture", "application/pdf", "pdf", 1, true, "FIXTURE"))
            set(model, "readerVisible", ReaderModel::readerVisible, true)
            set(model, "currentTitle", ReaderModel::currentTitle, "Selection chrome fixture")
            set(model, "pageImages", ReaderModel::pageImages, mapOf(0 to ReaderPageImage(bitmap)))
            set(model, "pageAspects", ReaderModel::pageAspects, mapOf(0 to 4f))
            ReaderModel::class.java.getDeclaredField("pageFraction").apply { isAccessible = true }.setFloat(model, .1f)
        }
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                lateinit var pages: NativeReaderPages
                lateinit var host: FrameLayout
                lateinit var clipboard: ClipboardManager
                var previous: ClipData? = null
                var collector: Job? = null
                try {
                    scenario.onActivity { activity ->
                        val density = activity.resources.displayMetrics.density
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                        host = FrameLayout(activity)
                        host.addView(route.view, FrameLayout.LayoutParams((320 * density).toInt(), (500 * density).toInt()))
                        activity.setContentView(host)
                        collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(true) } }
                        route.bind(true)
                        clipboard = activity.getSystemService(ClipboardManager::class.java)
                        previous = clipboard.primaryClip
                        check(previous?.let { clip -> (0 until clip.itemCount).all {
                            clip.getItemAt(it).uri == null && clip.getItemAt(it).intent == null && clip.getItemAt(it).text != null
                        } } != false) { "A restorable plain-text clipboard is required" }
                    }
                    await(scenario) {
                        pages = nativeTestViews(route.view).filterIsInstance<NativeReaderPages>().first()
                        pages.pageGeometry(0) != null && chromeView(route.view, "File info") != null && chromeView(route.view, "Reading appearance") != null
                    }
                    var upper = 0f; var lower = 0f
                    var pageTop = 0f; var pageHeight = 0f
                    scenario.onActivity {
                        val page = requireNotNull(pages.findViewHolderForAdapterPosition(0)).itemView
                        val pageBounds = screenBounds(page)
                        pageTop = pageBounds.top; pageHeight = pageBounds.height()
                        val density = pages.resources.displayMetrics.density
                        upper = screenBounds(requireNotNull(chromeView(route.view, "File info"))).bottom + 12 * density
                        lower = screenBounds(requireNotNull(chromeView(route.view, "Reading appearance"))).top - 16 * density
                        assertTrue("Fixture page must cover both chrome boundaries", upper > pageBounds.top && lower < pageBounds.bottom)
                    }
                    fun box(start: Int, end: Int, y: Float): TextBox {
                        val d = pages.resources.displayMetrics.density
                        return TextBox(start, end, .2f, (y - 4 * d - pageTop) / pageHeight,
                            .8f, (y + 4 * d - pageTop) / pageHeight)
                    }
                    fixture.act { set(it, "pageText", ReaderModel::pageText,
                        mapOf(0 to PageText("Upper\nLower", listOf(box(0, 5, upper), box(6, 11, lower))))) }
                    scenario.onActivity { route.bind(true) }
                    scenario.onActivity {
                        val location = IntArray(2).also(pages::getLocationOnScreen)
                        val now = SystemClock.uptimeMillis()
                        val event = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, pages.width / 2f, upper - location[1], 0)
                        try { pages.dispatchTouchEvent(event) } finally { event.recycle() }
                    }
                    SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 150)
                    scenario.onActivity {
                        val location = IntArray(2).also(pages::getLocationOnScreen)
                        val now = SystemClock.uptimeMillis()
                        val event = MotionEvent.obtain(now - ViewConfiguration.getLongPressTimeout(), now,
                            MotionEvent.ACTION_UP, pages.width / 2f, upper - location[1], 0)
                        try { pages.dispatchTouchEvent(event) } finally { event.recycle() }
                    }
                    fun action(label: String): View? {
                        val activity = pages.context as ReaderTestActivity
                        return activity.testViewWindows(includeDialogs = true).firstNotNullOfOrNull { root ->
                            nativeTestTextAction(root, label)
                        }
                    }
                    await(scenario) { action("Copy") != null }
                    fun checkChrome() = scenario.onActivity {
                        val header = screenBounds(requireNotNull(chromeView(route.view, "File info")))
                        val dock = screenBounds(requireNotNull(chromeView(route.view, "Reading appearance")))
                        val density = pages.resources.displayMetrics.density
                        for (label in listOf("Copy", "Select all", "Clear")) {
                            val target = requireNotNull(action(label))
                            val bounds = screenBounds(target)
                            assertTrue("$label overlaps header", bounds.top >= header.bottom - 1)
                            assertTrue("$label overlaps dock", bounds.bottom <= dock.top + 1)
                            assertTrue("$label must remain a 48 dp target", bounds.width() >= 48 * density - 1 && bounds.height() >= 48 * density - 1)
                        }
                    }
                    checkChrome()
                    scenario.onActivity {
                        clipboard.setPrimaryClip(ClipData.newPlainText("test", "sentinel"))
                        assertTrue(requireNotNull(action("Copy")).performClick())
                    }
                    await(scenario) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == "Upper" }
                    scenario.onActivity { assertTrue(requireNotNull(action("Select all")).performClick()) }
                    for ((width, height) in listOf(320 to 500, 240 to 340, 320 to 500)) {
                        scenario.onActivity {
                            val density = pages.resources.displayMetrics.density
                            route.view.layoutParams = FrameLayout.LayoutParams((width * density).toInt(), (height * density).toInt())
                            route.bind(true)
                        }
                        await(scenario) { route.view.width == (width * pages.resources.displayMetrics.density).toInt() && action("Copy") != null }
                        checkChrome()
                    }
                    scenario.onActivity {
                        clipboard.setPrimaryClip(ClipData.newPlainText("test", "sentinel"))
                        assertTrue(requireNotNull(action("Copy")).performClick())
                    }
                    await(scenario) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == "Upper\nLower" }
                    scenario.onActivity { assertTrue(requireNotNull(action("Clear")).performClick()) }
                    await(scenario) { action("Copy") == null }
                } finally {
                    scenario.onActivity {
                        val current = clipboard.primaryClip?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.text?.toString()
                        if (current in setOf("sentinel", "Upper", "Upper\nLower")) previous?.let(clipboard::setPrimaryClip) ?: clipboard.clearPrimaryClip()
                        collector?.cancel(); route.dispose()
                    }
                }
            }
        } finally { bitmap.recycle() }
    }

    @Suppress("UNCHECKED_CAST")
    private fun set(model: ReaderModel, name: String, property: KProperty<*>, value: Any?) {
        val delegate = ReaderModel::class.java.getDeclaredField("${name}\$delegate").apply { isAccessible = true }
            .get(model) as ReadWriteProperty<Any?, Any?>
        delegate.setValue(model, property, value)
    }

    private fun chromeView(root: View, description: String): View? =
        nativeTestViews(root).firstOrNull { it.isShown && (it.contentDescription?.toString() == description ||
            (description == "File info" && it is TextView && it.contentDescription?.toString() == "${it.text}, File info")) }

    private fun screenBounds(view: View): RectF {
        val location = IntArray(2).also(view::getLocationOnScreen)
        return RectF(location[0].toFloat(), location[1].toFloat(), (location[0] + view.width).toFloat(), (location[1] + view.height).toFloat())
    }

    private fun await(scenario: ActivityScenario<ReaderTestActivity>, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 8000
        while (true) {
            val ready = AtomicReference(false)
            scenario.onActivity { ready.set(condition()) }
            if (ready.get()) return
            assertTrue("Native page chrome did not settle", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(25)
        }
    }
}
