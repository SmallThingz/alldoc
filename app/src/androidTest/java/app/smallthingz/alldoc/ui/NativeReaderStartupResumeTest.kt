package app.smallthingz.alldoc.ui

import android.net.Uri
import android.os.SystemClock
import android.view.View
import smallthingz.ui.components.NativeCircularProgress
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

class NativeReaderStartupResumeTest {
    @Test fun pendingResumeLeavesHomeAvailableAndExplicitActionsWin() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            val (savedHash, _) = fixture.retained("<FictionBook><body><section><p>Saved startup document</p></section></body></FictionBook>")
            assertTrue(fixture.context.getSharedPreferences("reader", 0).edit()
                .putString("activeDocument", savedHash).commit())
            val replacement = File(fixture.context.root, "chosen.fb2").apply {
                writeText("<FictionBook><body><section><p>Explicit new document</p></section></body></FictionBook>")
            }
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val worker = ReaderModel::class.java.getDeclaredField("StateWorker").let {
                it.isAccessible = true; it.get(null) as ExecutorService
            }
            var blocker: Future<*>? = null
            try {
                fixture.launch(resume = true, width = 0, beforeCreate = {
                    blocker = worker.submit { entered.countDown(); check(release.await(20, TimeUnit.SECONDS)) }
                    assertTrue(entered.await(5, TimeUnit.SECONDS))
                })
                launchReaderTestActivity().use { scenario ->
                    var opens = 0
                    lateinit var app: NativeReaderApp
                    scenario.onActivity { activity ->
                        app = NativeReaderApp(activity, fixture.reader, null,
                            onOpen = { opens++; fixture.reader.open(Uri.fromFile(replacement)) },
                            onExport = { _, _ -> }, onShare = {}, onChooseStorage = {}, onPrint = {},
                            onLibraryAccess = {}, onInternalOpen = {}, onFullscreen = {},
                            externalDocument = { false }, savedState = null)
                        activity.setContentView(app.view)
                        app.start()
                    }
                    fun visibleText(text: String): View? = nativeTestViews(app.view)
                        .filterIsInstance<TextView>().firstOrNull { it.isShown && it.text.toString() == text }
                    fun action(label: String): View? = nativeTestViews(app.view).firstOrNull {
                        it.isShown && it.contentDescription?.toString() == label && it.isClickable
                    }
                    fun awaitLookup() = await("Pending resume did not expose Home and progress") {
                        var shown = false
                        scenario.onActivity {
                            shown = visibleText("Checking last document") != null &&
                                nativeTestViews(app.view).filterIsInstance<NativeCircularProgress>().any { it.isShown } &&
                                action("Settings") != null && visibleText("Cancel") != null
                            if (shown) {
                                assertTrue(fixture.reader.restoringLastDocument)
                                assertFalse(fixture.reader.readerVisible)
                            }
                        }
                        shown
                    }
                    awaitLookup()
                    scenario.onActivity {
                        assertTrue(requireNotNull(visibleText("Cancel")).performClick())
                        assertFalse(fixture.reader.restoringLastDocument)
                        assertNull(fixture.reader.source)
                        fixture.reader.restoreLastDocument()
                    }
                    awaitLookup()
                    scenario.onActivity {
                        assertTrue(app.back())
                        assertFalse("Back must not await the blocked store", fixture.reader.restoringLastDocument)
                    }
                    await("Home did not become interactive") {
                        var shown = false
                        scenario.onActivity { shown = action("Settings") != null }
                        shown
                    }
                    scenario.onActivity {
                        assertEquals(0, opens)
                        assertNull(fixture.reader.source)
                        fixture.reader.restoreLastDocument()
                    }
                    awaitLookup()
                    scenario.onActivity {
                        val oldCancel = requireNotNull(visibleText("Cancel"))
                        assertTrue(requireNotNull(action("Open")).performClick())
                        assertEquals(1, opens)
                        assertFalse(fixture.reader.restoringLastDocument)
                        assertTrue(fixture.reader.readerVisible)
                        assertTrue(fixture.reader.loading)
                        assertEquals(Uri.fromFile(replacement), fixture.reader.source)
                        val revision = ReaderModel::class.java.getDeclaredField("navigationRevision").apply { isAccessible = true }
                        val accepted = revision.getLong(fixture.reader)
                        oldCancel.performClick()
                        assertEquals("Old cancel must not mutate successor navigation", accepted, revision.getLong(fixture.reader))
                        assertTrue(fixture.reader.loading)
                        assertEquals(Uri.fromFile(replacement), fixture.reader.source)
                    }
                    release.countDown()
                    blocker!!.get(5, TimeUnit.SECONDS)
                    await("Late resume replaced the explicitly opened document") {
                        var ready = false
                        scenario.onActivity {
                            assertNull(fixture.reader.error)
                            ready = fixture.reader.info != null && !fixture.reader.loading
                        }
                        ready
                    }
                    fixture.stateBarrier()
                    scenario.onActivity {
                        assertFalse(fixture.reader.restoringLastDocument)
                        assertEquals(replacement.name, fixture.reader.currentTitle)
                        assertEquals(Uri.fromFile(replacement), fixture.reader.source)
                        assertNotEquals(savedHash, fixture.reader.documentHash)
                        app.dispose()
                    }
                }
            } finally {
                release.countDown()
                blocker?.get(5, TimeUnit.SECONDS)
            }
        }
    }

    private fun await(message: String, ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (!ready()) {
            check(SystemClock.uptimeMillis() < deadline) { message }
            SystemClock.sleep(16)
        }
    }
}
