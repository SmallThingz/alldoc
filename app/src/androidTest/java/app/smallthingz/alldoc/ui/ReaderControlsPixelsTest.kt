package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import app.smallthingz.alldoc.ReaderTestActivity
import smallthingz.ui.components.NativeSurface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 26)
class ReaderControlsPixelsTest {
    @Test fun hiddenChromeRevealsCurrentPixelsWithoutMovingDocument() {
        launchReaderTestActivity().use { scenario ->
            lateinit var chrome: NativeDocumentChrome
            lateinit var document: View
            lateinit var top: View
            lateinit var dock: View
            val palette = NativeReaderPalette(false, Color.WHITE, Color.RED, Color.BLUE, Color.BLACK, Color.BLACK, Color.BLACK)
            val state = NativeDocumentChromeState(identity = 1, active = true, title = "Document", loading = false,
                hasDocument = true, searching = false, query = "", searchCount = "", searchCanStep = false,
                searchUnavailable = false, searchTextFallback = false, searchRetry = false, canSearch = true,
                canShare = true, canExport = true, canContents = true, canNotes = false, notesVisible = false,
                textMode = false, horizontal = false, textAvailable = true, presentationAvailable = true,
                continuous = false, page = 0, pageCount = 3, sheets = emptyList(), selectedSheet = 0,
                working = null, palette = palette)
            val callbacks = NativeDocumentChromeCallbacks(allowed = { true }, home = {}, info = {}, share = {},
                export = {}, cancelWork = {}, openSearch = {}, query = { _, _ -> }, step = { _, _ -> },
                closeSearch = {}, searchFallback = {}, contents = {}, notes = {}, appearance = {},
                pageView = { _, _ -> }, textView = {}, jump = { _, _ -> }, sheet = { _, _ -> })
            scenario.onActivity { activity ->
                val root = FrameLayout(activity)
                document = View(activity).apply { setBackgroundColor(Color.WHITE) }
                chrome = NativeDocumentChrome(activity, callbacks)
                root.addView(document, FrameLayout.LayoutParams(-1, -1))
                root.addView(chrome, FrameLayout.LayoutParams(-1, -1))
                activity.setContentView(root)
                chrome.bind(state)
                top = readerChromeBar(chrome, Gravity.TOP)
                dock = readerChromeBar(chrome, Gravity.BOTTOM)
            }
            await("Chrome did not lay out") { var ready = false; scenario.onActivity { ready = top.isLaidOut && dock.isLaidOut && dock.height > 0 }; ready }
            fun bounds(view: View): Rect { val at = IntArray(2); view.getLocationInWindow(at); return Rect(at[0], at[1], at[0] + view.width, at[1] + view.height) }
            lateinit var documentBounds: Rect
            lateinit var topBounds: Rect
            lateinit var dockBounds: Rect
            scenario.onActivity { documentBounds = bounds(document); topBounds = bounds(top); dockBounds = bounds(dock); chrome.toggleFromDocumentTap(1) }
            val hidden = capture(scenario)
            try {
                scenario.onActivity { chrome.toggleFromDocumentTap(1) }
                val visible = capture(scenario)
                try {
                    assertTrue("Top chrome must paint pixels", changed(hidden, visible, topBounds) > 20)
                    assertTrue("Bottom chrome must paint pixels", changed(hidden, visible, dockBounds) > 20)
                    scenario.onActivity { assertEquals("Reveal moved the document", documentBounds, bounds(document)); chrome.toggleFromDocumentTap(1) }
                val hiddenAgain = capture(scenario)
                try {
                    assertEquals("Hiding must release top pixels", 0, changed(hidden, hiddenAgain, topBounds))
                    assertEquals("Hiding must release dock pixels", 0, changed(hidden, hiddenAgain, dockBounds))
                } finally { hiddenAgain.recycle() }
                scenario.onActivity { chrome.bind(state.copy(palette = palette.copy(surface = Color.GREEN))); chrome.toggleFromDocumentTap(1) }
                val updated = capture(scenario)
                try { assertTrue("Reopened chrome must draw current colors", changed(visible, updated, topBounds) > 20) }
                finally { updated.recycle() }
                scenario.onActivity { assertEquals("Reopening moved the document", documentBounds, bounds(document)); chrome.dispose() }
                } finally { visible.recycle() }
            } finally { hidden.recycle() }
        }
    }
    private fun changed(a: Bitmap, b: Bitmap, rect: Rect): Int {
        var count = 0
        for (y in rect.top.coerceAtLeast(0) until rect.bottom.coerceAtMost(a.height) step 4)
            for (x in rect.left.coerceAtLeast(0) until rect.right.coerceAtMost(a.width) step 4)
                if (a.getPixel(x, y) != b.getPixel(x, y)) count++
        return count
    }
    private fun capture(scenario: ActivityScenario<ReaderTestActivity>): Bitmap {
        SystemClock.sleep(100)
        var bitmap: Bitmap? = null
        val done = CountDownLatch(1)
        val status = AtomicInteger(PixelCopy.ERROR_UNKNOWN)
        scenario.onActivity { activity ->
            activity.verifyTestDisplay()
            val view = activity.window.decorView
            bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            PixelCopy.request(activity.window, requireNotNull(bitmap), { status.set(it); done.countDown() }, Handler(Looper.getMainLooper()))
        }
        val result = requireNotNull(bitmap)
        try { assertTrue(done.await(2, TimeUnit.SECONDS)); assertEquals(PixelCopy.SUCCESS, status.get()); return result }
        catch (failure: Throwable) { result.recycle(); throw failure }
    }
    private fun await(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5000
        while (!condition()) { check(SystemClock.uptimeMillis() < deadline) { message }; SystemClock.sleep(20) }
    }
}

/** Select the actual content bar, excluding the separate fixed-height safe-area backing and Find. */
internal fun readerChromeBar(chrome: NativeDocumentChrome, verticalGravity: Int): View =
    (0 until chrome.childCount).map(chrome::getChildAt).single { child ->
        val layout = child.layoutParams as FrameLayout.LayoutParams
        child is NativeSurface && layout.height == FrameLayout.LayoutParams.WRAP_CONTENT &&
            (layout.gravity and Gravity.VERTICAL_GRAVITY_MASK) == verticalGravity
    }
