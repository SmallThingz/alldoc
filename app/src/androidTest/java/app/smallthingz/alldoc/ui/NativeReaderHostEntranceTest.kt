package app.smallthingz.alldoc.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.EditText
import android.widget.FrameLayout
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.ReaderTestActivity
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeReaderHostEntranceTest {
    @Test fun committedLicensesBackReleasesTheRouteAndRestoresItsListOnReopen() {
        launchReaderTestActivity().use { scenario ->
            lateinit var host: NativeReaderHost
            val licenses = mutableListOf<NativeLicensesRoute>()
            fun mount(activity: ReaderTestActivity, saved: Bundle? = null) {
                val model = ViewModelProvider(activity)[ReaderModel::class.java]
                model.cancelAutomaticResume(); model.cancelLoading(); model.dismissError(); model.showReader(false)
                val home = Route(activity, Color.RED)
                host = NativeReaderHost(activity, activity, model, access = null, externalDocument = { false },
                    createRoute = { name ->
                        when (name) {
                            "home" -> home
                            "licenses" -> NativeLicensesRoute(activity, activity, onBack = { host.pop() }).also { licenses.add(it) }
                            else -> error("Unexpected test route $name")
                        }
                    }, savedState = saved, onReaderVisibility = {}, onCloseSearch = {}, onExport = { _, _ -> }, onPrint = {})
                activity.setContentView(host)
                host.start()
            }
            fun query() = nativeTestViews(licenses.last().view).filterIsInstance<EditText>().single()
            fun list() = nativeTestViews(licenses.last().view).filterIsInstance<RecyclerView>().single()
            fun viewport(): Pair<Int, Int>? {
                val list = list()
                val manager = list.layoutManager as LinearLayoutManager
                val index = manager.findFirstVisibleItemPosition()
                val row = manager.findViewByPosition(index) ?: return null
                return index to (manager.getDecoratedTop(row) - list.paddingTop)
            }
            scenario.onActivity { activity -> mount(activity); host.push("licenses") }
            try {
                await(scenario, "Licenses catalogue and query are ready") {
                    query().isEnabled && list().isShown && (list().adapter?.itemCount ?: 0) > 12 && !list().isLayoutRequested
                }
                scenario.onActivity {
                    // Whitespace retains the full list while exercising exact query restoration.
                    query().setText(" ")
                    (list().layoutManager as LinearLayoutManager).scrollToPositionWithOffset(8, 0)
                }
                await(scenario, "Licenses list is scrolled") { !list().isLayoutRequested && (viewport()?.first ?: 0) == 8 }
                lateinit var oldViewport: Pair<Int, Int>
                scenario.onActivity {
                    oldViewport = requireNotNull(viewport())
                    host.followBack(.4f)
                    assertFalse("Predictive Back temporarily covers Licenses", query().isEnabled)
                    host.cancelBack()
                    assertTrue("Cancelling must retain the original route", query().isEnabled && licenses.single().view.parent === host)
                    assertTrue(host.pop())
                }
                await(scenario, "Committed Back detaches Licenses") { licenses.single().view.parent == null }
                scenario.onActivity { activity ->
                    val saved = Bundle().also(host::saveState)
                    host.dispose()
                    mount(activity, saved)
                    assertEquals("Recreating Home must not load the evicted catalogue", 1, licenses.size)
                    host.push("licenses")
                    assertEquals(2, licenses.size)
                    assertNotSame(licenses.first().view, licenses.last().view)
                }
                await(scenario, "Reopened Licenses restores query and list offset after loading") {
                    query().isEnabled && query().text.toString() == " " && list().isShown && !list().isLayoutRequested &&
                        viewport() == oldViewport
                }
            } finally { scenario.onActivity { host.dispose() } }
        }
    }

    @Test fun rebindingTheFrontRouteKeepsItsExistingChildOrder() {
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                val fixture = attach(activity)
                try {
                    val host = fixture.host
                    val home = fixture.home
                    val initialReorders = home.frontRequests
                    host.push("home")
                    assertSame(home.view, host.getChildAt(host.childCount - 1))
                    assertEquals(initialReorders, home.frontRequests)
                    host.push("licenses")
                    assertSame(fixture.licenses.view, host.getChildAt(host.childCount - 1))
                    host.push("home")
                    assertSame(home.view, host.getChildAt(host.childCount - 1))
                    assertEquals(initialReorders + 1, home.frontRequests)
                } finally { fixture.host.dispose() }
            }
        }
    }

    @Test fun restoredCoveredEditorRemovalNotifiesWithoutMountingEditor() {
        ReaderPersistenceTest().Fixture().use { readerFixture ->
            readerFixture.launch()
            val bytes = "# Owned replacement document for restored-stack reconciliation\n".toByteArray()
            val original = File(readerFixture.context.root, "restored-editor-replacement.md").apply { writeBytes(bytes) }
            launchReaderTestActivity().use { scenario ->
                var host: NativeReaderHost? = null
                lateinit var licenses: Route
                lateinit var reader: Route
                val createdNames = mutableListOf<String>()
                val removalStacks = mutableListOf<List<String>>()
                try {
                    scenario.onActivity { activity ->
                        val model = readerFixture.reader
                        model.cancelAutomaticResume(); model.cancelLoading(); model.dismissError(); model.showReader(false)
                        val home = Route(activity, Color.RED)
                        licenses = Route(activity, Color.BLUE)
                        reader = Route(activity, Color.GREEN)
                        val routes = mapOf("home" to home, "licenses" to licenses, "reader" to reader)
                        val restored = Bundle().apply {
                            putStringArrayList("nativeReaderRoutes", arrayListOf("home", "edit", "licenses"))
                        }
                        val current = NativeReaderHost(activity, activity, model, access = null,
                            externalDocument = { true }, createRoute = { name ->
                                createdNames.add(name)
                                check(name != "edit") { "The restored covered editor must remain unmounted" }
                                routes.getValue(name)
                            }, savedState = restored, onReaderVisibility = {}, onCloseSearch = {},
                            onExport = { _, _ -> }, onPrint = {}, onEditorRemoved = {
                                val observed = Bundle()
                                requireNotNull(host).saveState(observed)
                                removalStacks.add(requireNotNull(observed.getStringArrayList("nativeReaderRoutes")).toList())
                            })
                        host = current
                        activity.setContentView(current)
                        current.start()
                    }
                    await(scenario, "The restored covering route is active") {
                        licenses.active && licenses.view.isAttachedToWindow && licenses.view.isShown
                    }
                    scenario.onActivity {
                        val saved = Bundle()
                        requireNotNull(host).saveState(saved)
                        assertEquals(listOf("home", "edit", "licenses"), saved.getStringArrayList("nativeReaderRoutes"))
                        assertEquals(listOf("licenses"), createdNames)
                        assertTrue("A covered editor still belongs to the restored stack", removalStacks.isEmpty())
                        assertEquals(0, licenses.disposals)
                    }

                    // A real owned external open replaces the restored stack through syncReaderRoute.
                    readerFixture.act { it.open(Uri.fromFile(original), mimeHint = "text/markdown") }
                    readerFixture.await { it.readerVisible && !it.loading && it.info != null }
                    await(scenario, "Reconciliation removes the unmounted editor and publishes the Host hook") {
                        reader.active && reader.view.isShown && removalStacks.isNotEmpty()
                    }
                    scenario.onActivity {
                        val saved = Bundle()
                        requireNotNull(host).saveState(saved)
                        assertEquals(listOf("home", "reader"), saved.getStringArrayList("nativeReaderRoutes"))
                        assertTrue(removalStacks.all { it == listOf("home", "reader") })
                        assertFalse("No old edit view exists to announce its own removal", createdNames.contains("edit"))
                        assertTrue(createdNames.contains("reader"))
                        assertFalse(licenses.active)
                        assertNull("The external replacement detaches the old Licenses view", licenses.view.parent)
                        assertEquals("The external replacement disposes Licenses once", 1, licenses.disposals)
                    }
                    assertArrayEquals(bytes, original.readBytes())
                    // This proves the Host hook, not App wiring or font release caused by that hook.
                    // Repeated edit-absent binds may call the idempotent hook more than once.
                } finally { scenario.onActivity { host?.dispose(); host = null } }
            }
        }
    }

    @Test fun entranceDrawsPriorRouteWithoutGivingItTouchFocusOrAccessibility() {
        assumeTrue(ValueAnimator.areAnimatorsEnabled())
        launchReaderTestActivity().use { scenario ->
            lateinit var fixture: Fixture
            var firstDrawPixel: Int? = null
            var firstDrawObserver: ViewTreeObserver? = null
            var firstDrawListener: ViewTreeObserver.OnDrawListener? = null
            scenario.onActivity { fixture = attach(it) }
            try {
                await(scenario, "Home layout") { fixture.host.width > 0 && fixture.home.view.height > 0 }
                var oldAccessibility = 0
                var oldDescendants = 0
                var oldFocusable = false
                var oldFocusableMode = 0
                var oldTouchFocusable = false
                scenario.onActivity {
                    assertTrue(fixture.home.target.requestFocus())
                    tap(fixture.host, fixture.host.width / 2f, fixture.host.height / 2f)
                }
                await(scenario, "The Home touch probe must work before navigation") { fixture.home.clicks == 1 }
                scenario.onActivity {
                    fixture.home.actions.clear()
                    fixture.home.clicks = 0
                    assertTrue(fixture.home.target.requestFocus())
                    oldAccessibility = fixture.home.view.importantForAccessibility
                    oldDescendants = fixture.home.view.descendantFocusability
                    oldFocusable = fixture.home.view.isFocusable
                    oldFocusableMode = fixture.home.view.focusable
                    oldTouchFocusable = fixture.home.view.isFocusableInTouchMode
                }
                var heldDownTime = 0L
                var heldX = 0f
                var heldY = 0f
                lateinit var entrance: Observation
                scenario.onActivity {
                    val observer = fixture.host.viewTreeObserver
                    val listener = ViewTreeObserver.OnDrawListener {
                        if (firstDrawPixel == null && fixture.licenses.view.parent === fixture.host &&
                            fixture.licenses.view.width > 0) {
                            firstDrawPixel = pixel(fixture.host, fixture.host.width / 2, fixture.host.height / 2)
                        }
                    }
                    firstDrawObserver = observer
                    firstDrawListener = listener
                    observer.addOnDrawListener(listener)
                    entrance = observeIntermediate(fixture, fixture.licenses) {
                        val clip = requireNotNull(fixture.licenses.view.clipBounds)
                        heldX = fixture.host.width / 2f
                        heldY = clip.top / 2f
                        assertEquals("The uncovered entrance must show Home, not the host background",
                            Color.RED, pixel(fixture.host, heldX.toInt(), heldY.toInt()))
                        val coveredY = (clip.top + clip.bottom) / 2
                        assertEquals("The incoming surface must fully obscure the previous route",
                            Color.BLUE, pixel(fixture.host, heldX.toInt(), coveredY))
                        assertEquals(View.VISIBLE, fixture.home.view.visibility)
                        assertFalse(fixture.home.active)
                        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,
                            fixture.home.view.importantForAccessibility)
                        assertEquals(ViewGroup.FOCUS_BLOCK_DESCENDANTS, fixture.home.view.descendantFocusability)
                        assertFalse(fixture.home.view.isFocusable)
                        assertFalse("The old child must relinquish keyboard focus", fixture.home.target.hasFocus())
                        assertFalse("An inactive child must not reacquire focus", fixture.home.target.requestFocus())
                        assertFalse("The underlay root must not acquire focus", fixture.home.view.requestFocus())
                        heldDownTime = SystemClock.uptimeMillis()
                        assertTrue(send(fixture.host, MotionEvent.ACTION_DOWN, heldDownTime, heldX, heldY))
                        assertTrue("The exposed underlay must not receive DOWN", fixture.home.actions.isEmpty())
                    }
                    fixture.host.push("licenses")
                }
                await(scenario, "The entrance must produce an actual draw") { firstDrawPixel != null }
                scenario.onActivity {
                    assertEquals("The first draw must retain Home before the incoming page advances",
                        Color.RED, checkNotNull(firstDrawPixel))
                }
                awaitObservation(scenario, entrance)
                await(scenario, "Entrance completion retires Home") {
                    fixture.home.view.visibility == View.GONE && fixture.licenses.view.clipBounds == null &&
                        fixture.licenses.view.translationX == 0f && fixture.licenses.view.translationY == 0f &&
                        fixture.licenses.view.alpha == 1f
                }
                scenario.onActivity {
                    assertTrue("The intercepted stream must remain owned through its late UP",
                        send(fixture.host, MotionEvent.ACTION_UP, heldDownTime, heldX, heldY))
                    assertTrue(fixture.home.actions.isEmpty())
                    assertTrue("The incoming route must not inherit the old gesture", fixture.licenses.actions.isEmpty())
                    assertTrue(fixture.licenses.target.requestFocus())
                    tap(fixture.host, fixture.host.width / 2f, fixture.host.height / 2f)
                }
                await(scenario, "A fresh tap works after entrance") { fixture.licenses.clicks == 1 }
                scenario.onActivity {
                    assertEquals(0, fixture.home.clicks)
                    assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), fixture.licenses.actions)
                    assertTrue(fixture.host.pop())
                }
                await(scenario, "Back restores Home") {
                    fixture.home.view.visibility == View.VISIBLE && fixture.home.active &&
                        fixture.licenses.view.parent == null
                }
                scenario.onActivity {
                    assertEquals(oldAccessibility, fixture.home.view.importantForAccessibility)
                    assertEquals(oldDescendants, fixture.home.view.descendantFocusability)
                    assertEquals(oldFocusable, fixture.home.view.isFocusable)
                    assertEquals("Return must preserve FOCUSABLE_AUTO, not just its Boolean value",
                        oldFocusableMode, fixture.home.view.focusable)
                    assertEquals(oldTouchFocusable, fixture.home.view.isFocusableInTouchMode)
                    assertTrue("Retired focus restrictions must be restored on return", fixture.home.target.requestFocus())
                    assertEquals(Color.RED, pixel(fixture.host, fixture.host.width / 2, fixture.host.height / 2))
                }
            } finally {
                scenario.onActivity {
                    val observer = firstDrawObserver
                    val listener = firstDrawListener
                    if (listener != null && observer?.isAlive == true) observer.removeOnDrawListener(listener)
                    fixture.host.dispose()
                }
            }
        }
    }

    @Test fun interruptedEntrancesKeepOnlyTheirOwnedUnderlayAndCannotHideReturnedRoute() {
        assumeTrue(ValueAnimator.areAnimatorsEnabled())
        launchReaderTestActivity().use { scenario ->
            lateinit var fixture: Fixture
            scenario.onActivity { fixture = attach(it) }
            try {
                await(scenario, "Home layout") { fixture.host.width > 0 && fixture.home.view.height > 0 }
                var priorDownTime = 0L
                lateinit var firstEntrance: Observation
                lateinit var secondEntrance: Observation
                scenario.onActivity {
                    fixture.home.disallowOnDown = true
                    priorDownTime = SystemClock.uptimeMillis()
                    assertTrue(send(fixture.host, MotionEvent.ACTION_DOWN, priorDownTime,
                        fixture.host.width / 2f, fixture.host.height / 2f))
                    assertEquals(listOf(MotionEvent.ACTION_DOWN), fixture.home.actions)
                    firstEntrance = observeIntermediate(fixture, fixture.licenses) {
                        send(fixture.host, MotionEvent.ACTION_MOVE, priorDownTime,
                            fixture.host.width / 2f, fixture.host.height / 2f)
                        assertEquals("Entrance cancels an old gesture despite its disallow-intercept request",
                            listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), fixture.home.actions)
                        fixture.host.push("licenses")
                        val y = requireNotNull(fixture.licenses.view.clipBounds).top / 2
                        assertEquals("A same-route render retains the original underlay", Color.RED,
                            pixel(fixture.host, fixture.host.width / 2, y))
                        assertFalse(fixture.home.active)
                        secondEntrance = observeIntermediate(fixture, fixture.examples) {
                            val y = requireNotNull(fixture.examples.view.clipBounds).top / 2
                            assertEquals("A superseding entrance uses the normalized prior page", Color.BLUE,
                                pixel(fixture.host, fixture.host.width / 2, y))
                            assertEquals(View.GONE, fixture.home.view.visibility)
                            assertEquals(0f, fixture.licenses.view.translationX, 0f)
                            assertEquals(0f, fixture.licenses.view.translationY, 0f)
                            assertNull("The retired entrance releases its clip", fixture.licenses.view.clipBounds)
                            assertEquals(1f, fixture.licenses.view.alpha, 0f)
                            assertFalse(fixture.licenses.active)
                            assertTrue(fixture.host.pop())
                        }
                        fixture.host.push("examples")
                    }
                    fixture.host.push("licenses")
                }
                awaitObservation(scenario, firstEntrance)
                awaitObservation(scenario, secondEntrance)
                await(scenario, "Interrupted entrance returns to Licences") {
                    fixture.licenses.active && fixture.licenses.view.visibility == View.VISIBLE &&
                        fixture.examples.view.visibility == View.GONE && fixture.licenses.view.clipBounds == null &&
                        fixture.licenses.view.translationX == 0f && fixture.licenses.view.translationY == 0f
                }
                // The full exit has completed after the interrupted entrance; flush posted frame work too.
                val renderedAgain = AtomicBoolean()
                scenario.onActivity {
                    fixture.host.postOnAnimation { fixture.host.postOnAnimation { renderedAgain.set(true) } }
                }
                await(scenario, "Returned route receives two more frames") { renderedAgain.get() }
                scenario.onActivity {
                    assertTrue(send(fixture.host, MotionEvent.ACTION_UP, priorDownTime,
                        fixture.host.width / 2f, fixture.host.height / 2f))
                    assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), fixture.home.actions)
                    assertTrue("The returned route must not inherit the retired gesture", fixture.licenses.actions.isEmpty())
                    assertEquals(0, fixture.home.clicks)
                    assertEquals(View.VISIBLE, fixture.licenses.view.visibility)
                    assertTrue(fixture.licenses.active)
                    assertEquals(View.GONE, fixture.home.view.visibility)
                    assertEquals(View.GONE, fixture.examples.view.visibility)
                    assertEquals(ViewGroup.FOCUS_AFTER_DESCENDANTS, fixture.licenses.view.descendantFocusability)
                    assertTrue(fixture.licenses.target.requestFocus())
                    assertEquals(Color.BLUE, pixel(fixture.host, fixture.host.width / 2, fixture.host.height / 2))
                    assertTrue(fixture.host.pop())
                }
                await(scenario, "Second Back reaches the original Home") {
                    fixture.home.active && fixture.home.view.visibility == View.VISIBLE &&
                        fixture.licenses.view.parent == null
                }
            } finally {
                scenario.onActivity { fixture.host.dispose() }
            }
        }
    }

    @Test fun reentrantBindingsCannotReactivateClosingRoutesOrRetireNewerEntrances() {
        assumeTrue(ValueAnimator.areAnimatorsEnabled())
        launchReaderTestActivity().use { scenario ->
            lateinit var fixture: Fixture
            scenario.onActivity { fixture = attach(it) }
            try {
                await(scenario, "Home layout") { fixture.host.width > 0 && fixture.home.view.height > 0 }
                var poppedFromBind = false
                lateinit var interruptedExit: Observation
                scenario.onActivity {
                    fixture.home.onBind = { active ->
                        if (!active && !poppedFromBind) {
                            poppedFromBind = true
                            assertTrue(fixture.host.pop())
                        }
                    }
                    interruptedExit = observeIntermediate(fixture, fixture.licenses) {
                        val y = requireNotNull(fixture.licenses.view.clipBounds).top / 2
                        assertEquals(Color.RED, pixel(fixture.host, fixture.host.width / 2, y))
                        assertFalse("An abandoned outer bind must not reactivate the closing route",
                            fixture.licenses.active)
                        assertFalse(fixture.home.active)
                        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,
                            fixture.licenses.view.importantForAccessibility)
                    }
                    fixture.host.push("licenses")
                    assertTrue("The underlay bind must have requested Back synchronously", poppedFromBind)
                    assertFalse(fixture.licenses.active)
                }
                awaitObservation(scenario, interruptedExit)
                await(scenario, "Reentrant Back restores Home") {
                    fixture.home.active && fixture.licenses.view.parent == null
                }
                var pushedFromBind = false
                lateinit var newerEntrance: Observation
                scenario.onActivity {
                    fixture.home.onBind = { active ->
                        if (!active && !pushedFromBind) {
                            pushedFromBind = true
                            fixture.host.push("examples")
                        }
                    }
                    newerEntrance = observeIntermediate(fixture, fixture.examples) {
                        val y = requireNotNull(fixture.examples.view.clipBounds).top / 2
                        assertEquals("The newer entrance retains its own blue underlay", Color.BLUE,
                            pixel(fixture.host, fixture.host.width / 2, y))
                        assertFalse(fixture.licenses.active)
                        assertTrue(fixture.examples.active)
                        assertEquals(View.GONE, fixture.home.view.visibility)
                    }
                    fixture.host.push("licenses")
                    assertTrue("The underlay bind must have pushed the replacement route", pushedFromBind)
                }
                awaitObservation(scenario, newerEntrance)
                await(scenario, "Only the newer entrance completes") {
                    fixture.examples.active && fixture.examples.view.clipBounds == null &&
                        fixture.examples.view.translationX == 0f && fixture.examples.view.translationY == 0f &&
                        fixture.licenses.view.visibility == View.GONE
                }
                scenario.onActivity {
                    fixture.home.onBind = null
                    assertEquals(Color.GREEN, pixel(fixture.host, fixture.host.width / 2, fixture.host.height / 2))
                    assertTrue(fixture.host.pop())
                }
                await(scenario, "The newer route returns to Licences") {
                    fixture.licenses.active && fixture.examples.view.visibility == View.GONE
                }
                scenario.onActivity { assertTrue(fixture.host.pop()) }
                await(scenario, "The original Home remains reachable") {
                    fixture.home.active && fixture.licenses.view.parent == null
                }
                scenario.onActivity {
                    assertEquals(View.FOCUSABLE_AUTO, fixture.home.view.focusable)
                    assertTrue(fixture.home.target.requestFocus())
                }
            } finally {
                scenario.onActivity { fixture.host.dispose() }
            }
        }
    }

    @Test fun settingsBackReturnsKeyboardFocusWithoutStealingTouchOrSupersedingRouteFocus() {
        assumeTrue("The stale-Back case requires a pending route exit", ValueAnimator.areAnimatorsEnabled())
        launchReaderTestActivity().use { scenario ->
            val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
            lateinit var host: NativeReaderHost
            lateinit var home: NativeReaderHomeRoute
            lateinit var settings: NativeReaderSettings
            lateinit var licenses: Route
            lateinit var settingsButton: View
            lateinit var backButton: View
            var originalTouchMode = false
            scenario.onActivity { activity ->
                originalTouchMode = activity.window.decorView.isInTouchMode
                val model = ViewModelProvider(activity)[ReaderModel::class.java]
                model.cancelAutomaticResume(); model.cancelLoading(); model.dismissError(); model.showReader(false)
                home = NativeReaderHomeRoute(activity, activity, model, null,
                    onOpen = {}, onInternalOpen = {}, onSettings = { host.push("settings") },
                    onAbout = {}, onAccess = {})
                settings = NativeReaderSettings(activity, model, null, { host.pop() }, {}, {}, {}, {})
                licenses = Route(activity, Color.BLUE)
                val routes = mapOf<String, NativeReaderRoute>("home" to home, "settings" to settings, "licenses" to licenses)
                host = NativeReaderHost(activity, activity, model, access = null,
                    externalDocument = { false }, createRoute = { routes.getValue(it) }, savedState = null,
                    onReaderVisibility = {}, onCloseSearch = {}, onExport = { _, _ -> }, onPrint = {})
                activity.setContentView(host); host.start()
                settingsButton = nativeTestViews(home.view).single { it.contentDescription == "Settings" }
                backButton = nativeTestViews(settings.view).single { it.contentDescription == "Back" }
            }
            fun settingsReady() = settings.view.isShown && settings.view.clipBounds == null &&
                settings.view.translationX == 0f && settings.view.translationY == 0f &&
                settings.view.alpha == 1f && backButton.isEnabled && home.view.visibility == View.GONE
            fun homeReady() = home.view.isShown && settingsButton.isEnabled && settings.view.visibility == View.GONE
            fun activateKeyboard(activity: ReaderTestActivity, target: View) {
                assertFalse(target.isInTouchMode)
                assertTrue(target.requestFocus())
                assertTrue(target.isFocused)
                assertTrue(activity.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN,
                    android.view.KeyEvent.KEYCODE_ENTER)))
                assertTrue(activity.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP,
                    android.view.KeyEvent.KEYCODE_ENTER)))
            }
            try {
                await(scenario, "Real Home controls are mounted") {
                    host.hasWindowFocus() && settingsButton.isShown && settingsButton.isEnabled && settingsButton.width > 0
                }
                // Capture policy belongs to Back admission, even when Settings was opened by touch.
                instrumentation.setInTouchMode(true)
                await(scenario, "Touch-origin Home") { settingsButton.isInTouchMode }
                scenario.onActivity { tap(settingsButton, settingsButton.width / 2f, settingsButton.height / 2f) }
                await(scenario, "Settings entrance from touch") { settingsReady() }
                instrumentation.setInTouchMode(false)
                await(scenario, "Keyboard return mode") { !backButton.isInTouchMode && backButton.hasWindowFocus() }
                scenario.onActivity { activateKeyboard(it, backButton) }
                await(scenario, "Keyboard Back restores the retained Home Settings control") {
                    homeReady() && settingsButton.isFocused
                }
                scenario.onActivity {
                    assertSame(settingsButton, nativeTestViews(home.view).single { it.contentDescription == "Settings" })
                    assertTrue(settingsButton.isFocused)
                }

                // Returning by touch must not request keyboard focus, regardless of the opening mode.
                scenario.onActivity { activateKeyboard(it, settingsButton) }
                await(scenario, "Settings entrance from keyboard") { settingsReady() }
                instrumentation.setInTouchMode(true)
                await(scenario, "Touch return mode") { backButton.isInTouchMode }
                scenario.onActivity { tap(backButton, backButton.width / 2f, backButton.height / 2f) }
                await(scenario, "Touch Back restores Home") { homeReady() }
                scenario.onActivity {
                    assertTrue(settingsButton.isInTouchMode)
                    assertFalse("Touch return must not focus Settings", settingsButton.isFocused)
                }

                instrumentation.setInTouchMode(false)
                await(scenario, "Keyboard mode for the pending-Back case") { !settingsButton.isInTouchMode }
                scenario.onActivity { activateKeyboard(it, settingsButton) }
                await(scenario, "Settings is ready for an interrupted Back") { settingsReady() }
                scenario.onActivity { activity ->
                    activateKeyboard(activity, backButton)
                    assertTrue("Back must still be exiting when the new route is accepted", settings.view.isShown)
                    assertFalse("An unfinished Back cannot restore Home focus", settingsButton.isFocused)
                    host.push("licenses")
                }
                await(scenario, "The superseding route owns the completed transition") {
                    licenses.active && licenses.view.isShown && licenses.view.clipBounds == null &&
                        licenses.view.translationX == 0f && licenses.view.translationY == 0f &&
                        licenses.view.alpha == 1f && settings.view.visibility == View.GONE
                }
                val laterFrames = AtomicBoolean()
                scenario.onActivity {
                    assertTrue(licenses.target.requestFocus())
                    host.postOnAnimation { host.postOnAnimation { laterFrames.set(true) } }
                }
                await(scenario, "The superseding route remains settled") { laterFrames.get() }
                scenario.onActivity {
                    assertTrue("A stale Settings Back must not take focus from the new route", licenses.target.isFocused)
                    assertFalse(settingsButton.isFocused)
                    assertEquals(View.GONE, home.view.visibility)
                }
            } finally {
                try { scenario.onActivity { host.dispose() } }
                finally { instrumentation.setInTouchMode(originalTouchMode) }
            }
        }
    }

    private class Route(context: Context, color: Int) : NativeReaderRoute {
        var active = false
        var disposals = 0
            private set
        var frontRequests = 0
        var clicks = 0
        var disallowOnDown = false
        var onBind: ((Boolean) -> Unit)? = null
        val actions = mutableListOf<Int>()
        val target = View(context).apply {
            isFocusableInTouchMode = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            contentDescription = "Synthetic route control"
            setOnTouchListener { _, event ->
                actions.add(event.actionMasked)
                if (disallowOnDown && event.actionMasked == MotionEvent.ACTION_DOWN) {
                    parent.requestDisallowInterceptTouchEvent(true)
                }
                false
            }
            setOnClickListener { clicks++ }
        }
        override val view = object : FrameLayout(context) {
            override fun bringToFront() {
                frontRequests++
                super.bringToFront()
            }
        }.apply {
            setBackgroundColor(color)
            isFocusableInTouchMode = true
            focusable = View.FOCUSABLE_AUTO
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            addView(target, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        override fun bind(active: Boolean) {
            this.active = active
            onBind?.invoke(active)
        }
        override fun dispose() { active = false; disposals++ }
    }

    private class Fixture(val host: NativeReaderHost, val home: Route, val licenses: Route, val examples: Route)

    private fun attach(activity: ReaderTestActivity): Fixture {
        val model = ViewModelProvider(activity)[ReaderModel::class.java]
        model.cancelAutomaticResume()
        model.cancelLoading()
        model.dismissError()
        model.showReader(false)
        val home = Route(activity, Color.RED)
        val licenses = Route(activity, Color.BLUE)
        val examples = Route(activity, Color.GREEN)
        val routes = mapOf("home" to home, "licenses" to licenses, "examples" to examples)
        val host = NativeReaderHost(activity, activity, model, access = null,
            externalDocument = { false }, createRoute = { routes.getValue(it) }, savedState = null,
            onReaderVisibility = {}, onCloseSearch = {}, onExport = { _, _ -> }, onPrint = {})
        host.setBackgroundColor(Color.MAGENTA)
        activity.setContentView(host)
        host.start()
        return Fixture(host, home, licenses, examples)
    }

    private class Observation {
        val done = AtomicBoolean()
        val failure = AtomicReference<Throwable?>()
    }

    private fun observeIntermediate(fixture: Fixture, incoming: Route, action: () -> Unit): Observation {
        val result = Observation()
        val deadline = SystemClock.uptimeMillis() + 5000
        val observe = object : Runnable {
            override fun run() {
                val clip = incoming.view.clipBounds
                if (incoming.view.height > 8 && clip != null && clip.top >= 4 && clip.top <= incoming.view.height - 4) {
                    try {
                        assertEquals(0, clip.left)
                        assertEquals(incoming.view.width, clip.right)
                        assertEquals(incoming.view.height, clip.bottom)
                        assertEquals("Reveal must keep horizontal geometry stationary", 0f, incoming.view.translationX, 0f)
                        assertEquals("Reveal must keep vertical geometry stationary", 0f, incoming.view.translationY, 0f)
                        action()
                    } catch (error: Throwable) { result.failure.set(error) }
                    result.done.set(true)
                } else if (SystemClock.uptimeMillis() < deadline && incoming.view.isAttachedToWindow) {
                    fixture.host.postOnAnimation(this)
                }
            }
        }
        fixture.host.postOnAnimation(observe)
        return result
    }

    private fun awaitObservation(scenario: ActivityScenario<ReaderTestActivity>, observation: Observation) {
        await(scenario, "An enabled real entrance must produce an intermediate frame") { observation.done.get() }
        observation.failure.get()?.let { throw it }
    }

    private fun await(scenario: ActivityScenario<ReaderTestActivity>, message: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5000
        var ready = false
        while (!ready && SystemClock.uptimeMillis() < deadline) {
            scenario.onActivity { ready = condition() }
            if (!ready) SystemClock.sleep(20)
        }
        assertTrue(message, ready)
    }

    private fun pixel(view: View, x: Int, y: Int): Int {
        val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        return try {
            val canvas = Canvas(bitmap)
            canvas.translate(-x.toFloat(), -y.toFloat())
            view.draw(canvas)
            bitmap.getPixel(0, 0)
        } finally { bitmap.recycle() }
    }

    private fun send(view: View, action: Int, downTime: Long, x: Float, y: Float): Boolean {
        val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
        return try { view.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    private fun tap(view: View, x: Float, y: Float) {
        val downTime = SystemClock.uptimeMillis()
        assertTrue(send(view, MotionEvent.ACTION_DOWN, downTime, x, y))
        assertTrue(send(view, MotionEvent.ACTION_UP, downTime, x, y))
    }
}
