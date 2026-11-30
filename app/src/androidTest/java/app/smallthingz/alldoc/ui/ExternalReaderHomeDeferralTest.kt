package app.smallthingz.alldoc.ui

import android.animation.ValueAnimator
import android.net.Uri
import android.view.ViewTreeObserver
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.test.platform.app.InstrumentationRegistry
import androidx.recyclerview.widget.LinearLayoutManager
import app.smallthingz.alldoc.state.CopySettings
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ExternalReaderHomeDeferralTest {
    @Test fun externalReaderDefersHomeUntilExitAndRetainsItsScrolledCollection() {
        assumeTrue("Exit-frame observation requires system animations", ValueAnimator.areAnimatorsEnabled())
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.store.saveCopySettings(CopySettings(enabled = false))
            // Distinct durable recents fill the real native collection, without shared user data.
            repeat(18) { fixture.retained("Home deferral retained fixture $it") }
            val source = File(fixture.context.root, "External home deferral.pdf")
            writeReaderPdf(source, pages = 2)
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(source)) }
            fixture.await { it.info != null && !it.loading && it.readerVisible && !it.recentLoading && it.recentDocuments.size >= 18 }
            launchReaderTestActivity().use { scenario ->
                lateinit var app: NativeReaderApp
                val deadline = SystemClock.uptimeMillis() + 20_000
                fun await(predicate: () -> Boolean) {
                    var ready = false
                    while (!ready && SystemClock.uptimeMillis() < deadline) {
                        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                        ready = predicate()
                        if (!ready) SystemClock.sleep(16)
                    }
                    assertTrue("Native reader fixture did not settle", ready)
                }
                fun action(root: View, label: String): View? {
                    if (root.isShown && root.contentDescription?.toString() == label && root.isClickable) return root
                    if (root is ViewGroup) for (index in 0 until root.childCount) {
                        action(root.getChildAt(index), label)?.let { return it }
                    }
                    return null
                }
                scenario.onActivity { activity ->
                    app = NativeReaderApp(activity, fixture.reader, null, onOpen = {}, onExport = { _, _ -> },
                        onShare = {}, onChooseStorage = {}, onPrint = {}, onLibraryAccess = {},
                        onInternalOpen = {}, onFullscreen = {}, externalDocument = { true }, savedState = null)
                    activity.setContentView(app.view)
                    app.start()
                }
                await {
                    var ready = false
                    scenario.onActivity { ready = action(app.view, "Home") != null }
                    ready && fixture.reader.readerVisible && !fixture.reader.pageLoading && fixture.reader.bitmap != null
                }
                // Inspect hidden as well as visible native views after the page is ready.
                scenario.onActivity { activity ->
                    assertNull("External reader must not construct the hidden Recents collection",
                        activity.nativeHomeCollection(false, visibleOnly = false))
                    assertNull("External reader must not construct the hidden Library collection",
                        activity.nativeHomeCollection(true, visibleOnly = false))
                }
                val exitFrames = ArrayList<Boolean>()
                val frameFailure = AtomicReference<Throwable?>()
                var listener: ViewTreeObserver.OnPreDrawListener? = null
                scenario.onActivity { activity ->
                    listener = ViewTreeObserver.OnPreDrawListener {
                        try {
                            if (fixture.reader.readerVisible) exitFrames.add(
                                activity.nativeHomeCollection(false, visibleOnly = false) != null)
                        } catch (failure: Throwable) { frameFailure.compareAndSet(null, failure) }
                        true
                    }.also { activity.window.decorView.viewTreeObserver.addOnPreDrawListener(it) }
                }
                try {
                    scenario.onActivity { assertTrue(requireNotNull(action(app.view, "Home")).performClick()) }
                    await { var ready = false; scenario.onActivity { ready = it.nativeHomeCollection(false) != null }; !fixture.reader.readerVisible && ready }
                } finally {
                    scenario.onActivity { activity -> listener?.let { activity.window.decorView.viewTreeObserver.removeOnPreDrawListener(it) } }
                }
                frameFailure.get()?.let { throw it }
                assertTrue("Home must be constructed beneath the still-visible reader during its exit", exitFrames.any { it })
                val home = AtomicReference<NativeHomeCollectionView>()
                await {
                    var ready = false
                    scenario.onActivity { activity ->
                        val view = activity.nativeHomeCollection(false)
                        if (view != null && (view.adapter?.itemCount ?: 0) >= 18 && view.canScrollVertically(1)) {
                            home.set(view)
                            ready = true
                        }
                    }
                    ready
                }
                scenario.onActivity { home.get().scrollBy(0, 700) }
                await { var position = 0; scenario.onActivity { position = nativeHomeScrollPosition(home.get()) }; position > 0 }
                var first = -1
                var offset = 0
                scenario.onActivity {
                    val manager = home.get().layoutManager as LinearLayoutManager
                    first = manager.findFirstVisibleItemPosition()
                    val child = requireNotNull(manager.findViewByPosition(first))
                    offset = child.top - home.get().paddingTop
                    assertTrue("Fixture must actually scroll into populated rows", first > 0 || offset < 0)
                    assertTrue(fixture.reader.showReader(true))
                }
                await { var ready = false; scenario.onActivity { ready = action(app.view, "Home") != null }; fixture.reader.readerVisible && ready }
                scenario.onActivity { activity ->
                    assertSame("A previously mounted Home must remain attached behind the reader", home.get(),
                        activity.nativeHomeCollection(false, visibleOnly = false))
                    assertTrue(app.back())
                }
                await { var ready = false; scenario.onActivity { ready = it.nativeHomeCollection(false) != null }; !fixture.reader.readerVisible && ready }
                scenario.onActivity { activity ->
                    val returned = activity.nativeHomeCollection(false)
                    assertSame("Back must retain the same native collection", home.get(), returned)
                    val manager = home.get().layoutManager as LinearLayoutManager
                    assertEquals("First visible row must survive the reader", first, manager.findFirstVisibleItemPosition())
                    assertEquals("Pixel offset must survive the reader", offset,
                        requireNotNull(manager.findViewByPosition(first)).top - home.get().paddingTop)
                    app.dispose()
                }
            }
        }
    }
}
