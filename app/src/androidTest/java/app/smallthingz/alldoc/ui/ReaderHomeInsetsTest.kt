package app.smallthingz.alldoc.ui

import android.animation.ValueAnimator
import android.graphics.PointF
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReaderHomeInsetsTest {
    private data class Geometry(val pager: RectF, val settings: RectF, val row: RectF)
    private data class Frame(val geometry: Geometry, val readerVisible: Boolean,
        val homeExposed: Boolean, val readerOrigin: PointF?, val barsVisible: Boolean)

    @SdkSuppress(minSdkVersion = 30)
    @Test fun retainedHomeKeepsItsHeaderAndRowPositionsThroughoutImmersiveReaderExit() {
        assumeTrue("This regression observes actual exit animation frames", ValueAnimator.areAnimatorsEnabled())
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        ReaderPersistenceTest().Fixture().use { fixture ->
            val file = File(fixture.context.root, "Home insets.pdf").also { writeReaderPdf(it, pages = 2) }
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(file)) }
            fixture.await { it.info != null && !it.loading }
            fixture.act { it.showReader(false) }
            val title = fixture.reader.currentTitle
            val hash = fixture.reader.documentHash
            launchReaderTestActivity().use { scenario ->
                lateinit var app: NativeReaderApp
                fun await(predicate: () -> Boolean) {
                    val deadline = SystemClock.uptimeMillis() + 20_000
                    var ready = false
                    while (!ready && SystemClock.uptimeMillis() < deadline) {
                        instrumentation.waitForIdleSync()
                        ready = predicate()
                        if (!ready) SystemClock.sleep(16)
                    }
                    assertTrue("Native home fixture did not settle", ready)
                }
                fun labelled(root: View, label: String): View? = nativeTestViews(root).firstOrNull {
                    it.isShown && (it.contentDescription?.toString() == label || it is TextView && it.text.toString() == label)
                }
                fun bounds(view: View): RectF {
                    val xy = IntArray(2); view.getLocationInWindow(xy)
                    return RectF(xy[0].toFloat(), xy[1].toFloat(), (xy[0] + view.width).toFloat(), (xy[1] + view.height).toFloat())
                }
                fun exposed(view: View): Boolean {
                    var current: View? = view
                    while (current != null) {
                        if (current.visibility != View.VISIBLE || current.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS) return false
                        current = current.parent as? View
                    }
                    return true
                }
                val fullscreen = AtomicBoolean()
                val barTypes = listOf(WindowInsetsCompat.Type.statusBars(), WindowInsetsCompat.Type.navigationBars(),
                    WindowInsetsCompat.Type.captionBar())
                fun visibleBars(insets: WindowInsetsCompat?): Boolean {
                    if (insets == null) return false
                    val present = barTypes.filter { type -> insets.getInsetsIgnoringVisibility(type).let {
                        it.left > 0 || it.top > 0 || it.right > 0 || it.bottom > 0
                    } }
                    return present.isNotEmpty() && present.all(insets::isVisible)
                }
                fun hiddenBars(insets: WindowInsetsCompat?) = insets != null && barTypes.none(insets::isVisible)
                scenario.onActivity { activity ->
                    WindowCompat.setDecorFitsSystemWindows(activity.window, false)
                    app = NativeReaderApp(activity, fixture.reader, null, onOpen = {}, onExport = { _, _ -> },
                        onShare = {}, onChooseStorage = {}, onPrint = {}, onLibraryAccess = {}, onInternalOpen = {},
                        onFullscreen = { enabled ->
                            fullscreen.set(enabled)
                            activity.window.attributes = activity.window.attributes.apply {
                                layoutInDisplayCutoutMode = when {
                                    !enabled -> WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
                                    Build.VERSION.SDK_INT >= 30 -> WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                                    else -> WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                                }
                            }
                            WindowCompat.getInsetsController(activity.window, activity.window.decorView).apply {
                                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                                if (enabled) hide(WindowInsetsCompat.Type.systemBars()) else show(WindowInsetsCompat.Type.systemBars())
                            }
                        }, externalDocument = { false }, savedState = null)
                    activity.setContentView(app.view)
                    app.start()
                }
                lateinit var pager: View
                lateinit var settings: View
                lateinit var row: View
                var reader: View? = null
                fun geometry() = Geometry(bounds(pager), bounds(settings), bounds(row))
                fun assertGeometry(expected: Geometry, actual: Geometry, phase: String) {
                    assertEquals("$phase pager", expected.pager, actual.pager)
                    assertEquals("$phase Settings", expected.settings, actual.settings)
                    assertEquals("$phase same document row", expected.row, actual.row)
                }
                await {
                    var ready = false
                    scenario.onActivity { activity -> ready = labelled(app.view, "Recents") != null && activity.nativeHomeRow(title, false) != null }
                    ready && !fullscreen.get()
                }
                var baseline: Geometry? = null
                var stable = 0
                await {
                    var current: Geometry? = null
                    scenario.onActivity { activity ->
                        pager = requireNotNull(labelled(app.view, "Recents")).parent as View
                        settings = requireNotNull(labelled(app.view, "Settings"))
                        row = requireNotNull(activity.nativeHomeRow(title, false))
                        current = geometry()
                        val bars = requireNotNull(ViewCompat.getRootWindowInsets(activity.window.decorView))
                        val reserved = bars.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars())
                        assertTrue("A nonzero real system-bar inset is required to exercise this regression", reserved.top > 0 || reserved.bottom > 0)
                    }
                    stable = if (current == baseline) stable + 1 else 0
                    baseline = current
                    stable >= 3
                }
                val before = requireNotNull(baseline)
                scenario.onActivity { assertTrue(row.performClick()) }
                await {
                    var ready = false
                    scenario.onActivity { activity ->
                        val bars = ViewCompat.getRootWindowInsets(activity.window.decorView)
                        ready = fixture.reader.readerVisible && fixture.reader.bitmap != null && fullscreen.get() &&
                            hiddenBars(bars)
                    }
                    ready
                }
                scenario.onActivity { activity ->
                    assertTrue("Home layout references remain attached behind the reader", pager.isAttachedToWindow && settings.isAttachedToWindow && row.isAttachedToWindow)
                    assertGeometry(before, geometry(), "Immersive retained Home")
                    assertFalse("Retained Home is not an input destination", exposed(pager))
                    for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP))
                        activity.dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_TAB))
                }
                await { var ready = false; scenario.onActivity { ready = labelled(app.view, "Home") != null }; ready }
                val frames = mutableListOf<Frame>()
                val failure = AtomicReference<Throwable?>()
                var listener: ViewTreeObserver.OnPreDrawListener? = null
                scenario.onActivity { activity ->
                    var root = requireNotNull(labelled(app.view, "Home"))
                    while (root.parent is View && root.parent !== app.view) root = root.parent as View
                    reader = root.takeIf { it.parent === app.view }
                    assertNotNull("Actual reader surface must exist before exit", reader)
                    listener = ViewTreeObserver.OnPreDrawListener {
                        try {
                            activity.verifyTestDisplay()
                            frames += Frame(geometry(), fixture.reader.readerVisible, exposed(pager),
                                reader?.takeIf { it.isAttachedToWindow }?.let { val rect = bounds(it); PointF(rect.left, rect.top) },
                                visibleBars(ViewCompat.getRootWindowInsets(activity.window.decorView)))
                        } catch (error: Throwable) { failure.compareAndSet(null, error) }
                        true
                    }.also { activity.window.decorView.viewTreeObserver.addOnPreDrawListener(it) }
                }
                try {
                    scenario.onActivity { assertTrue(requireNotNull(labelled(app.view, "Home")).performClick()) }
                    await {
                        var ready = false
                        scenario.onActivity { ready = !fixture.reader.readerVisible && !fullscreen.get() && exposed(pager) }
                        ready
                    }
                    var settled = 0
                    await {
                        var ready = false
                        scenario.onActivity { activity ->
                            failure.get()?.let { throw it }
                            val bars = ViewCompat.getRootWindowInsets(activity.window.decorView)
                            ready = visibleBars(bars) && geometry() == before
                        }
                        settled = if (ready) settled + 1 else 0
                        settled >= 3
                    }
                } finally {
                    scenario.onActivity { activity -> listener?.let { activity.window.decorView.viewTreeObserver.removeOnPreDrawListener(it) } }
                }
                scenario.onActivity {
                    failure.get()?.let { throw it }
                    assertTrue("The actual close must expose intermediate reader frames", frames.count { it.readerVisible } >= 2)
                    assertTrue("The reader must move during the sampled close", frames.filter { it.readerVisible }.mapNotNull { it.readerOrigin }.distinct().size >= 2)
                    assertTrue("The sampled close reaches active Home", frames.any { !it.readerVisible && it.homeExposed && it.barsVisible })
                    frames.forEachIndexed { index, frame ->
                        assertGeometry(before, frame.geometry, "Exit frame $index")
                        if (frame.readerVisible) assertFalse("Inactive Home cannot expose input in frame $index", frame.homeExposed)
                    }
                }
                // Reuse the original physical row coordinates only after Home owns input.
                val originalTarget = PointF(before.row.centerX(), before.row.centerY())
                var touchOwner: app.smallthingz.alldoc.ReaderTestActivity? = null
                scenario.onActivity { touchOwner = it }
                val activity = requireNotNull(touchOwner)
                val down = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, originalTarget.x, originalTarget.y, 0).apply {
                        source = InputDevice.SOURCE_TOUCHSCREEN
                    }
                    try { instrumentation.runOnMainSync {
                        activity.verifyTestDisplay()
                        assertTrue(activity.dispatchTouchEvent(event))
                    } } finally { event.recycle() }
                }
                await { var ready = false; scenario.onActivity { ready = fixture.reader.readerVisible && fixture.reader.documentHash == hash }; ready }
                scenario.onActivity { app.dispose() }
            }
        }
    }
}
