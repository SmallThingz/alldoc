package app.smallthingz.alldoc.ui

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnNextLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.DocumentMetadata
import app.smallthingz.alldoc.state.DocumentState
import app.smallthingz.alldoc.state.StoredDocument
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeDeterminateLinearProgress
import java.util.concurrent.TimeoutException

/** Service-node focus evidence in the owned fixture window, not View focus-flag simulation. */
@RunWith(AndroidJUnit4::class)
class NativeReaderAccessibilityFocusTest {
    @get:Rule val persistence = ReaderActivityPersistenceRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun draftsServiceFocusTransfersToListAndFocusedListDefersMerge() = withServiceFixture { scenario, automation ->
        lateinit var home: NativeReaderHome
        lateinit var recent: NativeHomeCollectionView
        lateinit var manager: LinearLayoutManager
        lateinit var inline: View
        lateinit var settings: View
        var calls = 0
        var created = false
        val documents = (1L..24L).map { id -> StoredDocument("service-focus-$id",
            DocumentMetadata("Reading notes $id.md", "text/markdown", 1024), DocumentState(), id) }
        val state = NativeReaderHomeState(recent = documents, currentTitle = documents.first().title,
            currentHash = documents.first().hash, hasMarkdownDrafts = true,
            colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE))
        fun listAction(): View = requireNotNull(manager.findViewByPosition(0))
            .findViewWithTag<View>("document-primary-action") ?: error("Drafts row is not mounted")
        fun resize(width: Int) {
            home.layoutParams = home.layoutParams.apply { this.width = home.context.readerDp(width) }
        }
        fun settled(width: Int) = home.hasWindowFocus() && home.width == home.context.readerDp(width) &&
            !home.isLayoutRequested && !recent.isLayoutRequested && !recent.isComputingLayout &&
            !recent.hasPendingAdapterUpdates() && recent.isPointerInputAdmitted
        var failure: Throwable? = null
        try {
            scenario.onActivity { activity ->
                // Preserve the local 900x340px Home content fixture inside the owned window's
                // safe area, as the production host does for Home. Never hide system chrome.
                val context = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply {
                    densityDpi = 160; fontScale = 1f
                })
                val decor = activity.window.decorView
                val width = decor.width.takeIf { it > 0 } ?: activity.resources.displayMetrics.widthPixels
                val height = decor.height.takeIf { it > 0 } ?: activity.resources.displayMetrics.heightPixels
                val insets = requireNotNull(ViewCompat.getRootWindowInsets(decor)) {
                    "Requires the attached fixture window's real insets"
                }
                val bars = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars())
                val safe = Insets.max(Insets.max(bars,
                    insets.getInsets(WindowInsetsCompat.Type.displayCutout())),
                    insets.getInsets(WindowInsetsCompat.Type.ime()))
                check(width - safe.left - safe.right >= 900 && height - safe.top - safe.bottom >= 340) {
                    "Requires a complete 900x340px owned fixture inside the safe window area; " +
                        "window=${width}x$height safe=$safe"
                }
                home = NativeReaderHome(context); created = true
                home.onMarkdownDrafts = { calls++ }
                home.onRecent = { calls++ }; home.onResume = { calls++ }
                home.onSettings = { calls++ }; home.onAbout = { calls++ }
                home.render(state)
                activity.setContentView(FrameLayout(activity).apply {
                    setPadding(safe.left, safe.top, safe.right, safe.bottom)
                    addView(home, FrameLayout.LayoutParams(900, 340))
                })
                recent = home.nativeHomeSection(0)
                manager = recent.layoutManager as LinearLayoutManager
                inline = requireNotNull(home.findViewWithTag<View>("inline-recent-drafts"))
                settings = nativeTestViews(home).single { it.isClickable && it.contentDescription?.toString() == "Settings" }
            }
            awaitMain(scenario) { settled(900) && inline.isShown && inline.isEnabled && manager.findViewByPosition(0) != null }
            val focus = ServiceFocus(automation, onMain(scenario) { target(inline) })
            val items = onMain(scenario) { recent.committedItems.map { it.key } }
            val adapter = onMain(scenario) { recent.adapter }
            val (initialTarget, beforeAcquire) = onMain(scenario) {
                target(inline) to focusAdmission(inline)
            }
            focus.acquire(initialTarget) {
                val afterAcquire = onMain(scenario) { focusAdmission(inline) }
                "appBefore=$beforeAcquire appAfter=$afterAcquire"
            }
            // One more layout is requested after the handoff is posted. The same Drafts
            // owner must survive that geometry-only deferral, with no Settings detour.
            var requestedAnotherLayout = false
            var completedLayouts = 0
            var publicationLayout = -1
            var observationLayout = -1
            var observedQueueBoundary = false
            var pendingAtObservation = false
            var listFocusedAtObservation = false
            var listMountedAtObservation = false
            var observationPosted = false
            var publicationPosted = false
            val mainQueue = Handler(Looper.getMainLooper())
            // Queue this behind Home.onLayout's handoff, BEFORE the publication
            // requests a traversal. A traversal that overtakes it invalidates the test.
            val handoffObservation = Runnable {
                observationLayout = completedLayouts
                pendingAtObservation = home.isLayoutRequested
                val action = manager.findViewByPosition(0)?.findViewWithTag<View>("document-primary-action")
                listMountedAtObservation = action != null
                listFocusedAtObservation = action?.isAccessibilityFocused == true
                observedQueueBoundary = true
            }
            val geometryPublication = Runnable {
                publicationLayout = completedLayouts
                home.requestLayout()
                requestedAnotherLayout = true
            }
            val geometryLayoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                completedLayouts++
                if (!requestedAnotherLayout) {
                    // A same-traversal second pass reposts Home's handoff too.
                    // Keep this observation behind the latest handoff, not its removed predecessor.
                    mainQueue.removeCallbacks(handoffObservation)
                    mainQueue.removeCallbacks(geometryPublication)
                    observationPosted = mainQueue.post(handoffObservation)
                    publicationPosted = mainQueue.postAtFrontOfQueue(geometryPublication)
                }
            }
            try {
                focus.expectOnlyFocusEvent(onMain(scenario) { target(inline) }) {
                    scenario.onActivity {
                        home.addOnLayoutChangeListener(geometryLayoutListener)
                        resize(360)
                    }
                    awaitMain(scenario) { observedQueueBoundary }
                    onMain(scenario) {
                        assertTrue("Both owned queue observations must be posted", observationPosted && publicationPosted)
                        assertTrue("Geometry publication must precede the handoff observation", requestedAnotherLayout)
                        assertEquals("A traversal overtook the handoff; transient deferral was not exercised",
                            publicationLayout, observationLayout)
                        assertTrue("The queued handoff must encounter pending geometry", pendingAtObservation)
                        assertTrue("The replacement Drafts action must be mounted", listMountedAtObservation)
                        assertFalse("Drafts must not take focus before geometry settles", listFocusedAtObservation)
                    }
                    awaitMain(scenario) { settled(360) && !inline.isShown && listAction().isShown && listAction().isEnabled }
                }
            } finally {
                scenario.onActivity {
                    // Retire the producer before its callbacks, including failure before first layout.
                    home.removeOnLayoutChangeListener(geometryLayoutListener)
                    mainQueue.removeCallbacks(geometryPublication)
                    mainQueue.removeCallbacks(handoffObservation)
                }
            }
            focus.assertFocused(onMain(scenario) { target(listAction()) })
            onMain(scenario) {
                assertSame(adapter, recent.adapter)
                assertEquals(items, recent.committedItems.map { it.key })
                assertEquals(0, manager.findFirstVisibleItemPosition())
                assertEquals(0, calls)
            }
            // Existing contract: collection accessibility focus defers a list-to-inline merge.
            // Never force the merge or manufacture focus flags to bypass that contract.
            focus.expectNoFocusEvent {
                scenario.onActivity { resize(900) }
                awaitMain(scenario) { settled(900) && !inline.isShown && listAction().isShown }
            }
            focus.assertFocused(onMain(scenario) { target(listAction()) })
            // Moving service focus elsewhere permits the deferred merge, without stealing it back.
            focus.acquire(onMain(scenario) { target(settings) })
            awaitMain(scenario) { settled(900) && inline.isShown && inline.isEnabled }
            focus.assertFocused(onMain(scenario) { target(settings) })
            // A later outgoing action that does NOT own accessibility focus cannot park/restore it.
            focus.expectNoFocusEvent {
                scenario.onActivity { resize(360) }
                awaitMain(scenario) { settled(360) && !inline.isShown && listAction().isShown }
            }
            focus.assertFocused(onMain(scenario) { target(settings) })
            scenario.onActivity { resize(900) }
            awaitMain(scenario) { settled(900) && inline.isShown && inline.isEnabled }
            focus.acquire(onMain(scenario) { target(inline) })
            focus.expectOnlyFocusEvent(onMain(scenario) { target(settings) }) {
                scenario.onActivity {
                    // Claim a new focus owner after layout and before the posted Drafts handoff.
                    home.doOnNextLayout {
                        if (!settings.isAccessibilityFocused)
                            check(settings.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null))
                    }
                    resize(360)
                }
                awaitMain(scenario) { settled(360) && !inline.isShown && listAction().isShown }
            }
            focus.assertFocused(onMain(scenario) { target(settings) })
            onMain(scenario) { assertSame(adapter, recent.adapter); assertEquals(items, recent.committedItems.map { it.key }); assertEquals(0, calls) }
        } catch (caught: Throwable) { failure = caught; throw caught }
        finally {
            try { if (created) scenario.onActivity { home.release() } }
            catch (cleanup: Throwable) { if (failure != null) failure.addSuppressed(cleanup) else throw cleanup }
        }
    }

    @Test fun progressServiceFocusTransfersOnlyFromTheReplacedIndicator() = withServiceFixture { scenario, automation ->
        lateinit var slot: ReaderProgressSlot
        lateinit var root: LinearLayout
        lateinit var determinate: NativeDeterminateLinearProgress
        lateinit var busy: View
        lateinit var other: Button
        val replacementFocusBeforeLayout = mutableListOf<Boolean>()
        var created = false
        var failure: Throwable? = null
        try {
            scenario.onActivity { activity ->
                root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                slot = ReaderProgressSlot(object : FrameLayout(activity) {
                    override fun requestSendAccessibilityEvent(child: View, event: AccessibilityEvent): Boolean {
                        val replacementFocus = event.eventType == AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED &&
                            child === busy
                        val beforeFirstLayout = replacementFocus && Looper.myLooper() == Looper.getMainLooper() &&
                            child.parent === this && child.isAttachedToWindow && !child.isLaidOut
                        // Observe at emission. UiAutomation still receives the framework event.
                        return super.requestSendAccessibilityEvent(child, event).also { forwarded ->
                            if (replacementFocus && forwarded) replacementFocusBeforeLayout += beforeFirstLayout
                        }
                    }
                })
                created = true
                determinate = NativeDeterminateLinearProgress(activity, Color.BLUE, Color.LTGRAY,
                    activity.resources.displayMetrics.density).apply {
                    bind(.25f, Color.BLUE, Color.LTGRAY, resources.displayMetrics.density, 1L, true)
                }
                busy = readerIndeterminateProgress(activity, Color.BLUE, Color.LTGRAY, readerProgressScope(slot.view))
                other = Button(activity).apply { text = "Unrelated fixture action" }
                root.addView(other, LinearLayout.LayoutParams(-1, 96))
                root.addView(slot.view, LinearLayout.LayoutParams(-1, 48))
                activity.setContentView(root)
                slot.show(determinate)
            }
            awaitMain(scenario) { root.hasWindowFocus() && !root.isLayoutRequested && determinate.isShown && determinate.width > 0 }
            val focus = ServiceFocus(automation, onMain(scenario) { target(determinate) })
            val determinateTarget = onMain(scenario) { target(determinate) }
            focus.assertRange(determinateTarget, expected = .25f)
            val admissionBeforeAcquire = onMain(scenario) { focusAdmission(determinate) }
            focus.acquire(determinateTarget) {
                "beforeAcquire=$admissionBeforeAcquire; atFailure=${onMain(scenario) { focusAdmission(determinate) }}"
            }
            // Official progress nodes omit text/description; range, role and window identify this transition.
            focus.expectFocusEvent(determinateTarget.copy(progress = null)) {
                onMain(scenario) {
                    assertFalse("The replacement must be a fresh, never-laid-out child", busy.isLaidOut)
                    assertFalse(busy.isAttachedToWindow)
                    slot.show(busy)
                    assertSame(slot.view, busy.parent)
                    assertTrue(busy.isAttachedToWindow)
                    assertFalse("The replacement is attached before its first layout", busy.isLaidOut)
                    assertNull(determinate.parent)
                }
                awaitMain(scenario) { busy.isShown && busy.isLaidOut && !busy.isLayoutRequested && busy.width > 0 && determinate.parent == null }
            }
            val emissions = onMain(scenario) { replacementFocusBeforeLayout.toList() }
            assertEquals("Expected the replacement's focus event to leave its parent before first layout",
                listOf(true), emissions)
            focus.assertFocused(onMain(scenario) { target(busy) })
            focus.assertRange(onMain(scenario) { target(busy) }, expected = null)
            focus.expectNoFocusEvent { scenario.onActivity { slot.show(busy) } }
            focus.assertFocused(onMain(scenario) { target(busy) })
            // Non-owner replacement cannot steal a genuine service focus on a sibling.
            focus.acquire(onMain(scenario) { target(other) })
            focus.expectNoFocusEvent {
                scenario.onActivity { slot.show(determinate) }
                awaitMain(scenario) { determinate.isShown && !determinate.isLayoutRequested && busy.parent == null }
            }
            focus.assertFocused(onMain(scenario) { target(other) })
            focus.assertRange(onMain(scenario) { target(determinate) }, .25f)
            // Loading ends while the focused indicator goes away and content awaits its first layout.
            focus.acquire(onMain(scenario) { target(determinate) })
            val content = onMain(scenario) { activity ->
                Button(activity).apply {
                    text = "Loaded fixture content"
                    root.addView(this, LinearLayout.LayoutParams(-1, 96))
                    slot.show(null)
                    assertTrue(isAttachedToWindow)
                    assertFalse("Content and progress retirement must precede the next layout", isLaidOut)
                    assertNull(determinate.parent)
                }
            }
            awaitMain(scenario) {
                slot.view.childCount == 0 && determinate.parent == null &&
                    content.isShown && content.isLaidOut && !content.isLayoutRequested
            }
            focus.assertNotFocused(determinateTarget)
            focus.assertVisible(onMain(scenario) { target(content) })
            // Null/remount/detach while a sibling owns focus must leave that sibling alone.
            focus.acquire(onMain(scenario) { target(other) })
            focus.expectNoFocusEvent {
                scenario.onActivity { slot.show(busy) }
                awaitMain(scenario) { busy.isShown && !busy.isLayoutRequested }
            }
            focus.assertFocused(onMain(scenario) { target(other) })
            focus.expectNoFocusEvent {
                scenario.onActivity { root.removeView(slot.view) }
                awaitMain(scenario) { !slot.view.isAttachedToWindow && slot.view.childCount == 0 }
            }
            focus.assertFocused(onMain(scenario) { target(other) })
        } catch (caught: Throwable) { failure = caught; throw caught }
        finally {
            try { if (created) scenario.onActivity { slot.show(null); root.removeView(slot.view) } }
            catch (cleanup: Throwable) { if (failure != null) failure.addSuppressed(cleanup) else throw cleanup }
        }
    }

    private fun withServiceFixture(block: (ActivityScenario<ReaderTestActivity>, UiAutomation) -> Unit) {
        check(Looper.myLooper() != Looper.getMainLooper())
        // This test needs the ordinary owned window. Do not silently fall back from an owned-display invocation.
        check(InstrumentationRegistry.getArguments().getString("alldocDisplayId") == null)
        val automation = requireNotNull(instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES))
        // Do not destroy/reconfigure the shared instance, set a global listener, or change services/settings.
        launchReaderTestActivity().use { scenario ->
            var ownedWindow = -1
            var ownedPackage = ""
            var failure: Throwable? = null
            try {
                awaitMain(scenario) { true }
                onMain(scenario) { activity ->
                    val node = requireNotNull(activity.window.decorView.createAccessibilityNodeInfo())
                    try { ownedWindow = node.windowId; ownedPackage = activity.packageName } finally { node.recycle() }
                }
                block(scenario, automation)
            } catch (caught: Throwable) { failure = caught; throw caught }
            finally {
                try {
                    // Clear only this fixture's current service focus; never touch another active window.
                    automation.rootInActiveWindow?.let { root ->
                        try {
                            if (root.windowId == ownedWindow && root.packageName?.toString() == ownedPackage) {
                                root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)?.let { focused ->
                                    try { focused.performAction(AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS) }
                                    finally { focused.recycle() }
                                }
                            }
                        } finally { root.recycle() }
                    }
                } catch (cleanup: Throwable) { if (failure != null) failure.addSuppressed(cleanup) else throw cleanup }
            }
        }
    }

    private data class Target(val window: Int, val pkg: String, val bounds: Rect,
        val description: String, val text: String, val role: String, val progress: Float?)

    private data class FocusAdmission(val accessibilityEnabled: Boolean?, val touchExplorationEnabled: Boolean?,
        val displayId: Int?, val windowFocused: Boolean, val attached: Boolean, val shown: Boolean,
        val enabled: Boolean, val accessibilityFocused: Boolean, val visibleBounds: Rect?)

    private fun focusAdmission(view: View): FocusAdmission {
        check(Looper.myLooper() == Looper.getMainLooper())
        val manager = view.context.getSystemService(AccessibilityManager::class.java)
        val bounds = Rect()
        return FocusAdmission(manager?.isEnabled, manager?.isTouchExplorationEnabled, view.display?.displayId,
            view.hasWindowFocus(), view.isAttachedToWindow, view.isShown, view.isEnabled, view.isAccessibilityFocused,
            bounds.takeIf { view.getGlobalVisibleRect(it) })
    }

    // View data identifies a current visible control, never supplies the focus assertion.
    private fun target(view: View): Target {
        check(Looper.myLooper() == Looper.getMainLooper())
        check(view.isAttachedToWindow && view.isShown && view.isEnabled && !view.isLayoutRequested)
        val node = requireNotNull(view.createAccessibilityNodeInfo())
        try {
            val bounds = Rect().also(node::getBoundsInScreen)
            check(!bounds.isEmpty && node.windowId >= 0)
            return Target(node.windowId, node.packageName.toString(), bounds,
                node.contentDescription?.toString().orEmpty(), node.text?.toString().orEmpty(), node.className.toString(), node.rangeInfo?.current)
        } finally { node.recycle() }
    }

    /** Private two-case helper; no listener ownership or cross-app tree traversal. */
    private class ServiceFocus(private val automation: UiAutomation, private val owner: Target) {
        private fun sameLabel(node: AccessibilityNodeInfo, target: Target) = node.windowId == target.window &&
            node.packageName?.toString() == target.pkg && node.className?.toString() == target.role &&
            node.contentDescription?.toString().orEmpty() == target.description && node.text?.toString().orEmpty() == target.text &&
            node.rangeInfo?.current == target.progress
        private fun matches(node: AccessibilityNodeInfo, target: Target): Boolean = sameLabel(node, target) &&
            Rect().also(node::getBoundsInScreen) == target.bounds
        private fun <T> root(block: (AccessibilityNodeInfo) -> T): T {
            val node = requireNotNull(automation.rootInActiveWindow) { "No active service root" }
            try {
                check(node.windowId == owner.window && node.packageName?.toString() == owner.pkg) { "Fixture no longer owns the active window" }
                return block(node)
            } finally { node.recycle() }
        }
        private fun <T> node(target: Target, block: (AccessibilityNodeInfo) -> T): T = root { root ->
            check(target.window == owner.window && target.pkg == owner.pkg)
            val pending = java.util.ArrayDeque<AccessibilityNodeInfo>()
            pending.add(AccessibilityNodeInfo.obtain(root))
            var found: AccessibilityNodeInfo? = null
            var visited = 0
            var ownedNodes = 0
            var foreignNodes = 0
            var labelMatches = 0
            var boundsMatches = 0
            // Diagnostics only: retain no service nodes and never use a near match for an action.
            val nearest = ArrayList<Pair<Int, String>>()
            fun quoted(value: String): String = "\"" + value.take(120)
                .replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") +
                (if (value.length > 120) "…(length=${value.length})" else "") + "\""
            try {
                while (pending.isNotEmpty()) {
                    val current = pending.removeFirst()
                    try {
                        check(++visited <= 2048 && pending.size <= 2048) { "Owned tree exceeded finite fixture bound" }
                        if (current.windowId == owner.window && current.packageName?.toString() == owner.pkg) {
                            ownedNodes++
                            val bounds = Rect().also(current::getBoundsInScreen)
                            val description = current.contentDescription?.toString().orEmpty()
                            val text = current.text?.toString().orEmpty()
                            val role = current.className.toString()
                            val progress = current.rangeInfo?.current
                            val differences = ArrayList<String>()
                            if (description != target.description) differences += "description"
                            if (text != target.text) differences += "text"
                            if (role != target.role) differences += "role"
                            if (progress != target.progress) differences += "progress"
                            if (bounds != target.bounds) differences += "bounds" else boundsMatches++
                            if (sameLabel(current, target)) labelMatches++
                            if (!current.isVisibleToUser) differences += "visibleToUser"
                            val score = (if (description.isNotEmpty() && description == target.description) 8 else 0) +
                                (if (text.isNotEmpty() && text == target.text) 8 else 0) +
                                (if (progress != null && progress == target.progress) 8 else 0) +
                                (if (bounds == target.bounds) 4 else 0) + (if (role == target.role) 2 else 0)
                            val detail = "mismatch=$differences window=${current.windowId} pkg=${owner.pkg} " +
                                "bounds=$bounds role=${quoted(role)} description=${quoted(description)} " +
                                "text=${quoted(text)} progress=$progress visible=${current.isVisibleToUser} " +
                                "enabled=${current.isEnabled} clickable=${current.isClickable} " +
                                "serviceFocused=${current.isAccessibilityFocused} children=${current.childCount}"
                            nearest += score to detail
                            nearest.sortByDescending { it.first }
                            if (nearest.size > 8) nearest.removeAt(nearest.lastIndex)
                        } else foreignNodes++ // Never serialize a foreign node's text or description.
                        if (matches(current, target) && current.isVisibleToUser) {
                            check(found == null) { "Ambiguous target node" }
                            found = AccessibilityNodeInfo.obtain(current)
                        }
                        check(pending.size + current.childCount <= 2048)
                        for (index in 0 until current.childCount) current.getChild(index)?.let(pending::add)
                    } finally { current.recycle() }
                }
                block(requireNotNull(found) {
                    "Current visible target absent from service tree; expected=$target; " +
                        "visited=$visited owned=$ownedNodes foreign=$foreignNodes " +
                        "sameLabel=$labelMatches sameBounds=$boundsMatches; " +
                        "nearestOwned=${nearest.joinToString(separator = "; ") { it.second }}"
                })
            } finally { found?.recycle(); while (pending.isNotEmpty()) pending.removeFirst().recycle() }
        }
        fun acquire(target: Target, describeLocalFailure: (() -> String)? = null) {
            expectFocusEvent(target) {
                node(target) { candidate ->
                    check(candidate.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)) {
                        val actionAdvertised = candidate.actionList.any { it.id == AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS }
                        val automationRequestsExploration = runCatching {
                            automation.serviceInfo?.let { it.flags and AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE != 0 }
                        }.getOrNull()
                        val local = describeLocalFailure?.let { describe ->
                            runCatching(describe).getOrElse { "appSnapshotUnavailable=${it.javaClass.simpleName}" }
                        }.orEmpty()
                        "Service accessibility focus action returned false; target=$target; " +
                            "nodeVisible=${candidate.isVisibleToUser} nodeEnabled=${candidate.isEnabled} " +
                            "nodeWasAccessibilityFocused=${candidate.isAccessibilityFocused} " +
                            "focusActionAdvertised=$actionAdvertised automationRequestsExploration=$automationRequestsExploration $local"
                    }
                }
            }
            assertFocused(target)
        }
        fun expectFocusEvent(target: Target, command: () -> Unit) {
            val event = automation.executeAndWaitForEvent(Runnable { command() }, { event ->
                if (event.eventType != AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED ||
                    event.windowId != owner.window || event.packageName?.toString() != owner.pkg) false
                else event.source?.let { source -> try { sameLabel(source, target) } finally { source.recycle() } } == true
            }, 5_000)
            try { assertEquals(owner.window, event.windowId); assertEquals(owner.pkg, event.packageName.toString()) }
            finally { event.recycle() }
        }
        fun expectOnlyFocusEvent(target: Target, command: () -> Unit) {
            val matches = mutableListOf<Boolean>()
            try {
                automation.executeAndWaitForEvent(Runnable { command() }, { event ->
                    if (event.eventType == AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED &&
                        event.windowId == owner.window && event.packageName?.toString() == owner.pkg) {
                        val matchesTarget = event.source?.let { source ->
                            try { sameLabel(source, target) } finally { source.recycle() }
                        } == true
                        matches += matchesTarget
                    }
                    false // Observe the entire interval so an intermediate or later focus event fails.
                }, 400).recycle()
            } catch (_: TimeoutException) { /* The filter consumes the full observation interval. */ }
            assertEquals("Expected one focus event for the intended target and no other focus events", listOf(true), matches)
        }
        fun expectNoFocusEvent(command: () -> Unit) {
            try {
                val event = automation.executeAndWaitForEvent(Runnable { command() }, { event ->
                    event.eventType == AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED &&
                        event.windowId == owner.window && event.packageName?.toString() == owner.pkg
                }, 400)
                try { fail("Non-owner/no-op change generated a new fixture accessibility focus event") }
                finally { event.recycle() }
            } catch (_: TimeoutException) { /* No focus event in the bounded observation; final node is checked separately. */ }
        }
        fun assertFocused(target: Target) = root { root ->
            val focus = requireNotNull(root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY))
            try { assertTrue("Service focus must be on the current visible target", focus.isVisibleToUser && focus.isAccessibilityFocused && matches(focus, target)) }
            finally { focus.recycle() }
        }
        fun assertNotFocused(target: Target) = root { root ->
            root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)?.let { focus ->
                try { assertFalse("Removed indicator cannot retain service focus", matches(focus, target)) }
                finally { focus.recycle() }
            }
        }
        fun assertVisible(target: Target) = node(target) { node -> assertTrue(node.isVisibleToUser) }

        fun assertRange(target: Target, expected: Float?) = node(target) { node ->
            if (expected == null) assertNull(node.rangeInfo)
            else assertEquals(expected, requireNotNull(node.rangeInfo).current, .001f)
        }
    }

    private fun <T> onMain(scenario: ActivityScenario<ReaderTestActivity>, block: (ReaderTestActivity) -> T): T {
        var result: Result<T>? = null
        scenario.onActivity { result = runCatching { block(it) } }
        return requireNotNull(result).getOrThrow()
    }
    private fun awaitMain(scenario: ActivityScenario<ReaderTestActivity>, condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 5_000
        do {
            if (onMain(scenario) { it.hasWindowFocus() && condition() }) return
            SystemClock.sleep(16)
        } while (SystemClock.uptimeMillis() < end)
        error("Owned fixture did not settle within 5 seconds")
    }
}
