package app.smallthingz.alldoc.ui

import android.animation.ValueAnimator
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.ReaderTestActivity
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeRetainedToolbarInputTest {
    @Test fun toolbarScrollStopsBehindAppearanceAndKeepsItsOffsetOnReturn() {
        assumeTrue("Reduced motion has no in-flight scroll to interrupt", ValueAnimator.areAnimatorsEnabled())
        ReaderPersistenceTest().Fixture().use { fixture ->
            val file = File(fixture.context.filesDir, "toolbar-motion.fb2").apply {
                writeText("<FictionBook><body><section><p>Toolbar motion</p><p>A retained reading surface.</p></section></body></FictionBook>")
            }
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(file)) }
            fixture.await { it.info != null && !it.loading }
            launchReaderTestActivity().use { scenario ->
                lateinit var app: NativeReaderApp
                lateinit var toolbar: HorizontalScrollView
                lateinit var appearance: View
                val deadline = SystemClock.uptimeMillis() + 10_000
                fun await(message: String, predicate: (ReaderTestActivity) -> Boolean) {
                    var ready = false
                    while (!ready && SystemClock.uptimeMillis() < deadline) {
                        scenario.onActivity { ready = predicate(it) }
                        if (!ready) SystemClock.sleep(16)
                    }
                    assertTrue(message, ready)
                }
                fun panelVisible(activity: ReaderTestActivity): Boolean = activity.testViewWindows(true).any { root ->
                    nativeTestTextAction(root, "Appearance") != null
                }
                scenario.onActivity { activity ->
                    app = NativeReaderApp(activity, fixture.reader, null, onOpen = {}, onExport = { _, _ -> },
                        onShare = {}, onChooseStorage = {}, onPrint = {}, onLibraryAccess = {},
                        onInternalOpen = {}, onFullscreen = {}, externalDocument = { false }, savedState = null)
                    activity.setContentView(FrameLayout(activity).apply {
                        val density = resources.displayMetrics.density
                        addView(app.view, FrameLayout.LayoutParams((180 * density).toInt(), (420 * density).toInt()))
                    })
                    app.start()
                }
                await("The native reading toolbar did not lay out") {
                    val action = nativeTestViews(app.view).firstOrNull { view ->
                        view.contentDescription?.toString() == "Reading appearance" && view.isEnabled
                    }
                    val scroll = action?.let { generateSequence(it.parent) { parent -> parent.parent }
                        .filterIsInstance<HorizontalScrollView>().firstOrNull() }
                    if (action != null && scroll != null && scroll.width > 0 && scroll.childCount == 1 &&
                        scroll.getChildAt(0).width > scroll.width) {
                        appearance = action; toolbar = scroll; true
                    } else false
                }
                SystemClock.sleep(250)
                val moving = AtomicInteger(-1)
                val failure = AtomicReference<Throwable>()
                var before = 0
                var target = 0
                scenario.onActivity {
                    before = toolbar.scrollX
                    target = (toolbar.getChildAt(0).width - toolbar.width + toolbar.paddingLeft + toolbar.paddingRight).coerceAtLeast(0)
                    assertTrue("The narrow toolbar must overflow", target - before > 4)
                    toolbar.setOnScrollChangeListener { _, x, _, _, _ ->
                        if (moving.get() < 0 && x > before) {
                            try {
                                val bounds = nativeTestBounds(appearance)
                                if (bounds != null && bounds.width() >= 24f && bounds.height() >= 24f) {
                                    assertTrue("Appearance must interrupt before the scroll target", x < target - 1)
                                    moving.set(x)
                                    assertTrue(appearance.performClick())
                                }
                            } catch (error: Throwable) { failure.set(error) }
                        }
                    }
                    toolbar.smoothScrollTo(target, 0)
                }
                await("No partial toolbar motion reached Appearance") { moving.get() >= 0 || failure.get() != null }
                failure.get()?.let { throw it }
                assertTrue(moving.get() > before && moving.get() < target - 1)
                await("The real appearance sheet did not open", ::panelVisible)
                SystemClock.sleep(100)
                var held = 0
                scenario.onActivity { held = toolbar.scrollX }
                SystemClock.sleep(400)
                scenario.onActivity {
                    assertEquals("A covered toolbar kept moving", held, toolbar.scrollX)
                    assertTrue("The old scroll must be cancelled before its target", held < target - 1)
                    assertTrue(app.back())
                }
                await("Appearance did not dismiss") { !panelVisible(it) }
                SystemClock.sleep(150)
                scenario.onActivity {
                    assertEquals("Returning replayed toolbar scrolling", held, toolbar.scrollX)
                    toolbar.setOnScrollChangeListener(null as View.OnScrollChangeListener?)
                    app.dispose()
                }
            }
        }
    }
}
