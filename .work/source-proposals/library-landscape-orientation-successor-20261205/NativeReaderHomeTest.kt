package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.PixelCopy
import android.view.View
import android.widget.FrameLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.core.app.ActivityScenario
import androidx.recyclerview.widget.RecyclerView
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.LibraryDocument
import java.io.File
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeReaderHomeTest {
    @get:Rule val persistence = ReaderActivityPersistenceRule()

    private class NarrowHomeEvidence(val directory: File, nonce: String,
        selector: String = "app.smallthingz.alldoc.ui.NativeReaderHomeTest#homeNavigationKeepsWholeLabelsAt240dpLargeText",
    ) {
        val captures = JSONArray()
        val receipt = JSONObject().put("schema", 1).put("nonce", nonce)
            .put("selector", selector)
            .put("scope", "owned ReaderTestActivity window with the attached Home layout fixture")
            .put("method", "Window PixelCopy after frame commit")
            .put("status", "incomplete_or_failed").put("captures", captures)
    }

    @android.annotation.TargetApi(29) // The exact selector only enters capture after the frame-commit API gate.
    private fun captureNarrowHomeWindow(
        scenario: ActivityScenario<ReaderTestActivity>,
        home: NativeReaderHome,
        evidence: NarrowHomeEvidence,
        phase: String,
        requireStableGeometry: Boolean = true,
        geometry: () -> JSONObject,
    ) {
        val deadline = SystemClock.uptimeMillis() + 2_500
        fun remaining() = (deadline - SystemClock.uptimeMillis()).coerceAtLeast(1)
        lateinit var owner: ReaderTestActivity
        lateinit var decor: View
        lateinit var token: android.os.IBinder
        lateinit var observer: android.view.ViewTreeObserver
        lateinit var bounds: Rect
        val decorOrigin = IntArray(2)
        lateinit var observed: JSONObject
        val movingGeometry = JSONArray()
        fun sample(stage: String, value: JSONObject) {
            movingGeometry.put(JSONObject().put("stage", stage).put("geometry", JSONObject(value.toString())))
        }
        var focus: View? = null
        val committed = CountDownLatch(1)
        val onCommit = Runnable { committed.countDown() }
        fun verify(activity: ReaderTestActivity) {
            activity.verifyTestDisplay()
            assertSame(owner, activity)
            assertSame(decor, activity.window.decorView)
            assertSame(token, decor.windowToken)
            assertSame(token, home.windowToken)
            assertSame(decor, home.rootView)
            assertSame(focus, home.findFocus())
            assertEquals(Display.DEFAULT_DISPLAY, requireNotNull(decor.display).displayId)
            assertArrayEquals(decorOrigin, IntArray(2).also(decor::getLocationOnScreen))
            assertTrue(decor.isHardwareAccelerated && decor.isAttachedToWindow && decor.hasWindowFocus() &&
                !decor.isLayoutRequested && home.isShown && !home.isLayoutRequested)
            assertEquals(bounds.width(), decor.width)
            assertEquals(bounds.height(), decor.height)
        }
        scenario.onActivity { activity ->
            owner = activity
            decor = activity.window.decorView
            token = requireNotNull(decor.windowToken)
            bounds = Rect(0, 0, decor.width, decor.height)
            decor.getLocationOnScreen(decorOrigin)
            check(!bounds.isEmpty && bounds.width().toLong() * bounds.height() <= 16_777_216)
            focus = home.findFocus()
            verify(activity)
            observed = geometry()
            if (!requireStableGeometry) sample("before-frame-commit", observed)
            observer = decor.viewTreeObserver
            observer.registerFrameCommitCallback(onCommit)
            decor.postInvalidateOnAnimation()
        }
        try { assertTrue("$phase frame commit timed out", committed.await(remaining(), TimeUnit.MILLISECONDS)) }
        finally { scenario.onActivity { if (observer.isAlive) observer.unregisterFrameCommitCallback(onCommit) } }
        val copied = CompletableFuture<Bitmap>()
        val bitmap = try {
            scenario.onActivity { activity ->
                verify(activity)
                val current = geometry()
                if (requireStableGeometry)
                    assertEquals("$phase changed before the committed window was copied", observed.toString(), current.toString())
                else sample("before-pixel-copy", current)
                val destination = Bitmap.createBitmap(bounds.width(), bounds.height(), Bitmap.Config.ARGB_8888)
                try {
                    PixelCopy.request(activity.window, Rect(bounds), destination, { status ->
                        if (status == PixelCopy.SUCCESS) {
                            if (!copied.complete(destination)) destination.recycle()
                        } else {
                            destination.recycle()
                            copied.completeExceptionally(AssertionError("$phase PixelCopy status $status"))
                        }
                    }, Handler(Looper.getMainLooper()))
                } catch (requestFailure: Throwable) {
                    destination.recycle()
                    throw requestFailure
                }
            }
            copied.get(remaining(), TimeUnit.MILLISECONDS)
        } catch (failure: Throwable) {
            copied.whenComplete { image, _ -> image?.recycle() }
            copied.cancel(false)
            throw failure
        }
        try {
            scenario.onActivity { activity ->
                verify(activity)
                val current = geometry()
                if (requireStableGeometry)
                    assertEquals("$phase changed during PixelCopy", observed.toString(), current.toString())
                else sample("after-pixel-copy", current)
            }
            if (!requireStableGeometry) observed.put("geometrySamples", movingGeometry)
                .put("geometryPixelAlignment", "moving_failure_samples_not_pixel_exact")
            val file = File(evidence.directory, "$phase.png")
            check(file.createNewFile())
            val hash = MessageDigest.getInstance("SHA-256")
            try {
                DigestOutputStream(file.outputStream(), hash).use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                evidence.captures.put(observed.put("phase", phase).put("png", file.name)
                    .put("sha256", hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) })
                    .put("bytes", file.length()).put("width", bitmap.width).put("height", bitmap.height)
                    .put("displayId", Display.DEFAULT_DISPLAY).put("decorOriginOnScreen", JSONArray(decorOrigin.toList()))
                    .put("sourceRectInWindow", JSONArray(listOf(bounds.left, bounds.top, bounds.right, bounds.bottom))))
            } catch (writeFailure: Throwable) {
                if (!file.delete()) writeFailure.addSuppressed(IllegalStateException("Could not remove incomplete owned PNG"))
                throw writeFailure
            }
        } finally { bitmap.recycle() }
    }

    @Test(timeout = 45_000)
    fun dpadTraversesRecycledLibraryRowsAndOpensTheVisibleLastCaptionAtDoubleFontSize() = verifyRecycledLibraryDpad(false)

    @Test(timeout = 45_000) fun populatedCompactLandscapeLibraryTraversesAndOpensAtDoubleFontSize() =
        verifyRecycledLibraryDpad(true)

    private fun verifyRecycledLibraryDpad(landscape: Boolean) {
        val mime = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        val documents = (1L..18L).map { id ->
            val number = id.toString().padStart(2, '0')
            LibraryDocument(id, null, "Report $number.pptx", mime, 1024,
                "content://native-home-keyboard-end/$id", 1, 1)
        }
        val opened = mutableListOf<LibraryDocument>()
        val requireSettlingEdge = InstrumentationRegistry.getArguments()
            .getString("alldocRequireLibraryDpadSettlingEdge") == "true"
        val completedSettlingEdges = mutableListOf<String>()
        class TraversalKey(val target: Int, val downTime: Long) {
            var downHandledByWindow: Boolean? = null
            var upHandledByWindow: Boolean? = null
            var positionOnDown = RecyclerView.NO_POSITION
            var downLayout: String? = null
            var settlingEdgeOnDown = false
            var boundary = "windowDown"
            var eventsSeen = 0
            var targetAttaches = 0
            var targetDetaches = 0
            val events = ArrayList<String>(12)
            val recent = ArrayDeque<String>(8)

            fun record(event: String) {
                eventsSeen++
                val observed = "$boundary:$event"
                if (events.size < 12) events.add(observed)
                if (recent.size == 8) recent.removeFirst()
                recent.addLast(observed)
            }

            fun diagnostic() = "downLayout={$downLayout} " +
                "windowDownHandled=$downHandledByWindow windowUpHandled=$upHandledByWindow " +
                "targetAttaches=$targetAttaches targetDetaches=$targetDetaches " +
                "events=$eventsSeen firstEvents=$events lastEvents=$recent"
        }
        fun traverseLibrary(scenario: ActivityScenario<ReaderTestActivity>) {
            lateinit var owner: ReaderTestActivity
            lateinit var token: android.os.IBinder
            lateinit var home: NativeReaderHome
            lateinit var library: NativeHomeCollectionView
            var mountedHome: NativeReaderHome? = null
            var listenedLibrary: NativeHomeCollectionView? = null
            var removeKeyObserver: (() -> Unit)? = null
            var removeNavigationObservers: (() -> Unit)? = null
            var traversalKey: TraversalKey? = null
            var recycledRows = 0
            val completedTransitions = ArrayList<String>(documents.lastIndex)
            var finalCaptionAndOpenVerified = false
            var traversalPassed = false
            var captionEvidence: NarrowHomeEvidence? = null
            var captionEvidencePublished = false
            var windowCaptureAttempted = false
            fun publishTraversalEvidence() {
                val instrumentation = InstrumentationRegistry.getInstrumentation()
                instrumentation.sendStatus(2, Bundle().apply {
                    putString("stream", "ALLDOC_LIBRARY_DPAD_FLOW " +
                        "completed=${completedTransitions.size}/${documents.lastIndex} " +
                        "finalCaptionAccessibilityAndOpenVerified=$finalCaptionAndOpenVerified\n")
                })
                completedTransitions.forEach { transition ->
                    instrumentation.sendStatus(2, Bundle().apply {
                        putString("stream", "ALLDOC_LIBRARY_DPAD_TRANSITION $transition\n")
                    })
                }
                instrumentation.sendStatus(2, Bundle().apply {
                    putString("stream", "ALLDOC_LIBRARY_DPAD_SETTLING_EDGE " +
                        "completed=${completedSettlingEdges.size} ${completedSettlingEdges.firstOrNull().orEmpty()}\n")
                })
                captionEvidence?.takeUnless { captionEvidencePublished }?.let { evidence ->
                    evidence.receipt.put("status", if (traversalPassed) "passed" else "incomplete_or_failed")
                        .put("finalCaptionAccessibilityAndOpenVerified", finalCaptionAndOpenVerified)
                        .put("completedTransitions", completedTransitions.size)
                        .put("completedSettlingEdges", completedSettlingEdges.size)
                    val report = evidence.receipt.toString()
                    val output = File(evidence.directory, "receipt.json")
                    check(output.createNewFile())
                    output.writeText(report + "\n")
                    captionEvidencePublished = true
                    instrumentation.sendStatus(2, Bundle().apply {
                        putString("stream", "ALLDOC_LIBRARY_CAPTION_PNG $report\n")
                    })
                }
            }
            val recycler = RecyclerView.RecyclerListener { holder ->
                if (holder.itemViewType == NativeHomeKind.RECENT.ordinal) recycledRows++
            }
            fun verifyOwner(activity: ReaderTestActivity) {
                activity.verifyTestDisplay()
                assertSame(owner, activity)
                assertSame(token, owner.window.decorView.windowToken)
                assertSame(owner.window.decorView, library.rootView)
                assertTrue(library.isAttachedToWindow && library.isShown && library.hasWindowFocus())
                assertTrue(library.isPointerInputAdmitted)
            }
            fun focusedPosition(): Int = owner.currentFocus?.let(library::findContainingViewHolder)
                ?.bindingAdapterPosition ?: RecyclerView.NO_POSITION
            fun activeTrace() = traversalKey?.takeIf { it.downLayout != null }
            fun focusLabel(view: View?): String = when (view) {
                null -> "none"
                library -> "collection"
                else -> library.findContainingViewHolder(view)?.bindingAdapterPosition?.toString()
                    ?: view.javaClass.simpleName
            }
            fun captureLibraryWindow(phase: String, movingFailure: Boolean = false) {
                if (!landscape || windowCaptureAttempted) return
                windowCaptureAttempted = true
                val retainedHome = checkNotNull(mountedHome) { "No owned Home window was mounted for failure capture" }
                check(Build.VERSION.SDK_INT >= 29) { "Library caption evidence requires API 29+ frame commit" }
                val instrumentation = InstrumentationRegistry.getInstrumentation()
                val nonce = InstrumentationRegistry.getArguments().getString("alldocEvidenceNonce")
                    ?: java.util.UUID.randomUUID().toString().replace("-", "")
                require(nonce.matches(Regex("[0-9a-f]{32}")))
                val directory = File(instrumentation.targetContext.cacheDir, "home-library-caption-$nonce")
                check(directory.mkdir()) { "Library caption evidence directory already exists or cannot be created" }
                val evidence = NarrowHomeEvidence(directory, nonce,
                    "app.smallthingz.alldoc.ui.NativeReaderHomeTest#populatedCompactLandscapeLibraryTraversesAndOpensAtDoubleFontSize")
                captionEvidence = evidence
                // The same bounded owned-window helper also captures an early focus escape.
                // Observe all attached captions; the intended next holder may not exist yet.
                captureNarrowHomeWindow(scenario, retainedHome, evidence, phase, requireStableGeometry = !movingFailure) {
                    verifyOwner(owner)
                    fun rect(view: View?, clipped: Boolean) = view?.let { nativeHomeBounds(it, clipped) }?.let {
                        JSONArray(listOf(it.left, it.top, it.right, it.bottom))
                    } ?: JSONObject.NULL
                    val captions = JSONArray()
                    for (index in 0 until library.childCount) {
                        val row = library.getChildAt(index)
                        val title = row.findViewWithTag<smallthingz.ui.components.NativeText>("document-title") ?: continue
                        val layout = title.layout
                        val lines = JSONArray()
                        if (layout != null) for (line in 0 until layout.lineCount) lines.put(JSONObject()
                            .put("left", layout.getLineLeft(line)).put("right", layout.getLineRight(line))
                            .put("top", layout.getLineTop(line)).put("bottom", layout.getLineBottom(line))
                            .put("visibleEnd", layout.getLineVisibleEnd(line)).put("ellipsisCount", layout.getEllipsisCount(line)))
                        captions.put(JSONObject().put("position", library.getChildAdapterPosition(row))
                            .put("rowInWindow", rect(row, false)).put("rowVisibleInWindow", rect(row, true))
                            .put("captionInWindow", rect(title, false)).put("captionVisibleInWindow", rect(title, true))
                            .put("captionText", title.getText().toString()).put("captionTextColorArgb", title.currentTextColor)
                            .put("captionLayoutHeight", layout?.height ?: JSONObject.NULL).put("captionLines", lines)
                            .put("captionAncestorGeometry", nativeHomeGeometryDiagnostic(title)))
                    }
                    JSONObject().put("fixtureAppearance", "explicit_light_app_palette_fixed_home_bounds")
                        .put("homeBackgroundInstalled", retainedHome.background != null)
                        .put("homeInWindow", rect(retainedHome, false))
                        .put("homeVisibleInWindow", rect(retainedHome, true))
                        .put("collectionInWindow", rect(library, false)).put("collectionVisibleInWindow", rect(library, true))
                        .put("captions", captions).put("expectedPosition", traversalKey?.target ?: documents.lastIndex)
                        .put("focusedPosition", focusedPosition()).put("focusOwner", focusLabel(owner.currentFocus))
                        .put("focusInWindow", rect(owner.currentFocus, false)).put("focusVisibleInWindow", rect(owner.currentFocus, true))
                        .put("collectionPadding", JSONArray(listOf(library.paddingLeft, library.paddingTop,
                            library.paddingRight, library.paddingBottom)))
                        .put("fontScale", retainedHome.resources.configuration.fontScale)
                        .put("densityDpi", retainedHome.resources.displayMetrics.densityDpi)
                }
            }

            fun captureDownLayout(key: TraversalKey): String {
                val manager = requireNotNull(library.layoutManager)
                val source = owner.currentFocus?.let(library::findContainingItemView)
                val last = if (manager.childCount > 0) manager.getChildAt(manager.childCount - 1) else null
                val bounds = android.graphics.Rect()
                fun decoratedEnd(child: View?): Int? = child?.let {
                    manager.getDecoratedBoundsWithMargins(it, bounds)
                    bounds.bottom
                }
                val positions = (0 until manager.childCount).mapNotNull { index ->
                    manager.getChildAt(index)?.let(library::getChildAdapterPosition)
                }
                val lastEnd = decoratedEnd(last)
                val limit = manager.height + ((manager.height - manager.paddingTop - manager.paddingBottom) / 3f).toInt()
                key.settlingEdgeOnDown = library.scrollState == RecyclerView.SCROLL_STATE_SETTLING &&
                    !manager.isSmoothScrolling && !library.clipToPadding && !library.isLayoutSuppressed &&
                    !library.isLayoutRequested && !library.isComputingLayout && !library.hasPendingAdapterUpdates() &&
                    key.positionOnDown == key.target - 1 && positions.lastOrNull() == key.positionOnDown &&
                    key.target !in positions && lastEnd != null && lastEnd >= limit
                return "scrollState=${library.scrollState} smoothScrolling=${manager.isSmoothScrolling} " +
                    "layoutRequested=${library.isLayoutRequested} computingLayout=${library.isComputingLayout} " +
                    "pendingUpdates=${library.hasPendingAdapterUpdates()} " +
                    "height=${manager.height} padding=${manager.paddingTop}/${manager.paddingBottom} " +
                    "clipToPadding=${library.clipToPadding} sourceEnd=${decoratedEnd(source)} " +
                    "lastPosition=${positions.lastOrNull()} lastEnd=$lastEnd ordinaryFillLimit=$limit " +
                    "attachedPositions=$positions targetInLayout=${key.target in positions}"
            }
            fun press(activity: ReaderTestActivity, code: Int, target: Int? = null) {
                verifyOwner(activity)
                val down = SystemClock.uptimeMillis()
                traversalKey = target?.let { TraversalKey(it, down) }
                fun event(action: Int) = KeyEvent(down, SystemClock.uptimeMillis(), action, code, 0, 0,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_DPAD)
                try { activity.window.injectInputEvent(event(KeyEvent.ACTION_DOWN)) }
                finally { activity.window.injectInputEvent(event(KeyEvent.ACTION_UP)) }
            }

            try {
                scenario.onActivity { activity ->
                    owner = activity
                    activity.verifyTestDisplay()
                    val context = android.view.ContextThemeWrapper(activity, app.smallthingz.alldoc.R.style.Theme_AllDoc).apply {
                        applyOverrideConfiguration(android.content.res.Configuration().apply { fontScale = 2f })
                    }
                    // Use the production route's resolved light palette and page backdrop.
                    // A transparent fixture must not combine hardcoded black text with an inherited dark window.
                    val palette = NativeReaderTheme.palette(context, AppAppearance(AppTheme.LIGHT, paper = true, tint = false))
                    val colors = NativeHomeColors(palette.content, palette.muted, palette.accent, palette.surface,
                        palette.raised, palette.muted, Color.WHITE, field = palette.field, onAccent = palette.onAccent,
                        paperTexture = palette.paper, basePalette = palette.colorScheme.pageControls, colorScheme = palette.colorScheme)
                    home = NativeReaderHome(context).also { mountedHome = it }.apply {
                        background = NativeReaderTheme.background(context, palette)
                        onLibrary = { opened.add(it) }
                        restoreHomeState(Bundle().apply { putInt("tab", 1) })
                        render(NativeReaderHomeState(entries = documents.map { LibraryEntry.Document(it) },
                            colors = colors))
                    }
                    library = home.nativeHomeSection(1)
                    activity.setContentView(FrameLayout(activity).apply {
                        setBackgroundColor(palette.surface)
                        if (landscape) {
                            assertEquals(android.content.res.Configuration.ORIENTATION_LANDSCAPE,
                                activity.resources.configuration.orientation)
                            assertTrue(activity.window.decorView.width > activity.window.decorView.height)
                        }
                        addView(home, FrameLayout.LayoutParams(context.readerDp(360), context.readerDp(if (landscape) 240 else 400)))
                    })
                }
                awaitView(scenario) {
                    owner.nativeHomeCollection(true) === library && library.hasWindowFocus() &&
                        library.isPointerInputAdmitted &&
                        library.adapter?.itemCount == documents.size && !library.isLayoutRequested &&
                        library.findViewHolderForAdapterPosition(0)?.itemView?.isShown == true
                }
                scenario.onActivity { activity ->
                    token = requireNotNull(activity.window.decorView.windowToken)
                    verifyOwner(activity)
                    assertEquals(2f, home.resources.configuration.fontScale, 0f)
                    assertEquals("Fixture must fit its owned window", nativeHomeBounds(home, clipped = false), nativeHomeBounds(home))
                    assertEquals("Compact Library must have one vertical lane", 1,
                        (library.layoutManager as androidx.recyclerview.widget.StaggeredGridLayoutManager).spanCount)
                    assertNull("The last document must begin offscreen", library.findViewHolderForAdapterPosition(documents.lastIndex))
                    assertNull(owner.nativeHomeRow(documents.last().title, library = true))
                    if (library.isInTouchMode) press(activity, KeyEvent.KEYCODE_DPAD_DOWN)
                }
                awaitView(scenario) { !library.isInTouchMode }
                scenario.onActivity { activity ->
                    verifyOwner(activity)
                    val first = requireNotNull(owner.nativeHomeRow(documents.first().title, library = true))
                    // Seed only the first visible row. The remaining focus moves must come from D-pad.
                    assertTrue(first.requestFocus())
                    assertEquals(0, focusedPosition())
                    library.addRecyclerListener(recycler)
                    listenedLibrary = library
                    val childObserver = object : RecyclerView.OnChildAttachStateChangeListener {
                        private fun observe(child: View, attached: Boolean) {
                            val trace = activeTrace() ?: return
                            val position = library.getChildAdapterPosition(child)
                            if (position == trace.target) {
                                if (attached) trace.targetAttaches++ else trace.targetDetaches++
                            }
                            trace.record("child(position=$position,attached=$attached)")
                        }

                        override fun onChildViewAttachedToWindow(view: View) = observe(view, attached = true)
                        override fun onChildViewDetachedFromWindow(view: View) = observe(view, attached = false)
                    }
                    val focusObserver = android.view.ViewTreeObserver.OnGlobalFocusChangeListener { old, new ->
                        activeTrace()?.record("focus(${focusLabel(old)}→${focusLabel(new)})")
                    }
                    val tree = library.viewTreeObserver
                    library.addOnChildAttachStateChangeListener(childObserver)
                    tree.addOnGlobalFocusChangeListener(focusObserver)
                    removeNavigationObservers = {
                        traversalKey = null
                        library.removeOnChildAttachStateChangeListener(childObserver)
                        val attachedTree = if (tree.isAlive) tree else library.viewTreeObserver
                        if (attachedTree.isAlive) attachedTree.removeOnGlobalFocusChangeListener(focusObserver)
                    }
                    val window = activity.window
                    val previous = requireNotNull(window.callback)
                    val observer = object : android.view.Window.Callback by previous {
                        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                            val attempt = traversalKey?.takeIf {
                                event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.downTime == it.downTime &&
                                    event.deviceId == KeyCharacterMap.VIRTUAL_KEYBOARD && event.source == InputDevice.SOURCE_DPAD
                            }
                            if (attempt != null) when (event.action) {
                                KeyEvent.ACTION_DOWN -> {
                                    attempt.positionOnDown = focusedPosition()
                                    attempt.downLayout = captureDownLayout(attempt)
                                }
                                KeyEvent.ACTION_UP -> {
                                    attempt.boundary = "windowUp"
                                    attempt.record("focusAtUp(${focusedPosition()})")
                                }
                            }
                            val handled = previous.dispatchKeyEvent(event)
                            // ViewRoot can run focus navigation after an unhandled window dispatch.
                            if (attempt != null) when (event.action) {
                                KeyEvent.ACTION_DOWN -> {
                                    attempt.downHandledByWindow = handled
                                    attempt.boundary = "afterWindowDown"
                                }
                                KeyEvent.ACTION_UP -> {
                                    attempt.upHandledByWindow = handled
                                    attempt.boundary = "afterWindowUp"
                                }
                            }
                            return handled
                        }
                    }
                    window.callback = observer
                    removeKeyObserver = { if (window.callback === observer) window.callback = previous }
                }
                for (position in 1..documents.lastIndex) {
                    scenario.onActivity { activity ->
                        assertEquals("Previous Library row must own the next key", position - 1, focusedPosition())
                        press(activity, KeyEvent.KEYCODE_DPAD_DOWN, target = position)
                    }
                    var lastObservation = "No post-key poll"
                    var lastNavigation = "No navigation snapshot"
                    var sawReadyLayout = false
                    awaitView(scenario, timeoutMessage = {
                        "D-pad transition ${position - 1} → $position timed out: " +
                            "sawReadyLayout=$sawReadyLayout; $lastObservation; $lastNavigation"
                    }) {
                        check(opened.isEmpty()) { "D-pad navigation opened a document at row $position" }
                        val layoutRequested = library.isLayoutRequested
                        val computingLayout = library.isComputingLayout
                        val pendingUpdates = library.hasPendingAdapterUpdates()
                        val windowFocused = library.hasWindowFocus()
                        val ready = !layoutRequested && !computingLayout && !pendingUpdates && windowFocused
                        val actual = focusedPosition()
                        if (ready) {
                            sawReadyLayout = true
                            check(actual == position - 1 || actual == position) {
                                "D-pad skipped row $position or lost Library focus " +
                                    "(actual=$actual owner=${focusLabel(owner.currentFocus)} scrollState=${library.scrollState}); " +
                                    "${traversalKey?.diagnostic()}"
                            }
                            if (actual == position) {
                                val key = requireNotNull(traversalKey)
                                // Retain each completed key's actual dispatch geometry; publishing here
                                // would change the timing of the next key and its settling-edge sample.
                                completedTransitions.add("${position - 1}→$position " +
                                    "settlingEdgeOnDown=${key.settlingEdgeOnDown} ${key.diagnostic()}")
                                if (key.settlingEdgeOnDown && key.downHandledByWindow == false &&
                                    key.upHandledByWindow == false && key.targetAttaches > 0) {
                                    completedSettlingEdges.add("${position - 1}→$position ${key.diagnostic()}")
                                }
                                return@awaitView true
                            }
                        }
                        val key = requireNotNull(traversalKey)
                        check(key.target == position)
                        lastNavigation = key.diagnostic()
                        val target = library.findViewHolderForAdapterPosition(position)?.itemView
                        lastObservation = "focused=$actual focusType=${owner.currentFocus?.javaClass?.simpleName} " +
                            "focusOnDown=${key.positionOnDown} windowDownHandled=${key.downHandledByWindow} " +
                            "windowUpHandled=${key.upHandledByWindow} windowFocused=$windowFocused " +
                            "touchMode=${library.isInTouchMode} inputAdmitted=${library.isPointerInputAdmitted} " +
                            "layoutRequested=$layoutRequested computingLayout=$computingLayout pendingUpdates=$pendingUpdates " +
                            "scrollState=${library.scrollState} targetAttached=${target?.isAttachedToWindow} " +
                            "targetShown=${target?.isShown} targetFocusable=${target?.hasFocusable()} targetEnabled=${target?.isEnabled}"
                        false
                    }
                }
                // Focus can enter the last holder before its keyboard-driven reveal has finished.
                var lastDraw = Long.MIN_VALUE
                var previousCaption: RectF? = null
                var captionPolls = 0
                var readyCaptionPolls = 0
                var freshCaptionDraws = 0
                var captionObservation = "No final-caption poll"
                scenario.onActivity { lastDraw = it.window.decorView.drawingTime }
                awaitView(scenario, timeoutMessage = {
                    "Final Library caption did not settle after all D-pad transitions: " +
                        "polls=$captionPolls readyPolls=$readyCaptionPolls freshDraws=$freshCaptionDraws; " +
                        captionObservation
                }) {
                    captionPolls++
                    if (!library.hasWindowFocus() || library.scrollState != RecyclerView.SCROLL_STATE_IDLE ||
                        library.layoutManager?.isSmoothScrolling == true || library.isLayoutRequested ||
                        library.isComputingLayout || library.hasPendingAdapterUpdates() ||
                        focusedPosition() != documents.lastIndex) {
                        captionObservation = "ready=false focused=${focusedPosition()} " +
                            "focusType=${owner.currentFocus?.javaClass?.simpleName} " +
                            "windowFocused=${library.hasWindowFocus()} inputAdmitted=${library.isPointerInputAdmitted} " +
                            "touchMode=${library.isInTouchMode} scrollState=${library.scrollState} " +
                            "smoothScrolling=${library.layoutManager?.isSmoothScrolling} " +
                            "layoutRequested=${library.isLayoutRequested} computingLayout=${library.isComputingLayout} " +
                            "pendingUpdates=${library.hasPendingAdapterUpdates()} " +
                            "draw=${owner.window.decorView.drawingTime} lastDraw=$lastDraw previous=$previousCaption"
                        previousCaption = null
                        return@awaitView false
                    }
                    readyCaptionPolls++
                    val caption = library.findViewHolderForAdapterPosition(documents.lastIndex)?.itemView
                        ?.findViewWithTag<View>("document-title")
                    val bounds = caption?.let { nativeHomeBounds(it, clipped = false) }
                    val draw = owner.window.decorView.drawingTime
                    val stable = bounds != null && draw > lastDraw && bounds == previousCaption
                    captionObservation = "ready=true focused=${focusedPosition()} " +
                        "captionAttached=${caption?.isAttachedToWindow} captionShown=${caption?.isShown} " +
                        "captionSize=${caption?.width}x${caption?.height} bounds=$bounds previous=$previousCaption " +
                        "draw=$draw lastDraw=$lastDraw newDraw=${draw > lastDraw} stable=$stable"
                    if (draw > lastDraw) {
                        freshCaptionDraws++
                        previousCaption = bounds
                        lastDraw = draw
                    }
                    if (!stable) owner.window.decorView.postInvalidateOnAnimation()
                    stable
                }
                captureLibraryWindow("final-caption-before-assert")
                scenario.onActivity { activity ->
                    verifyOwner(activity)
                    assertTrue("Keyboard traversal must cross recycled document holders", recycledRows > 0)
                    assertNull("The first row must have left the viewport", library.findViewHolderForAdapterPosition(0))
                    val target = documents.last()
                    val last = requireNotNull(owner.nativeHomeRow(target.title, library = true))
                    assertSame(last, owner.currentFocus)
                    assertEquals(documents.lastIndex, focusedPosition())
                    val caption = requireNotNull(last.findViewWithTag<smallthingz.ui.components.NativeText>("document-title"))
                    val fullCaption = requireNotNull(nativeHomeBounds(caption, clipped = false))
                    assertEquals("The complete caption must be exposed by keyboard focus", fullCaption, nativeHomeBounds(caption))
                    assertTrue(requireNotNull(nativeHomeBounds(library)).contains(fullCaption))
                    assertEquals(target.title, caption.getText())
                    val layout = requireNotNull(caption.layout)
                    assertTrue(layout.lineCount > 0)
                    assertEquals(target.title.length, layout.getLineVisibleEnd(layout.lineCount - 1))
                    assertTrue((0 until layout.lineCount).all { layout.getEllipsisCount(it) == 0 })
                    assertTrue(layout.height <= caption.height + 1f)
                    assertTrue((0 until layout.lineCount).all {
                        layout.getLineLeft(it) >= 0f && layout.getLineRight(it) <= caption.width + 1f
                    })
                    val node = requireNotNull(last.createAccessibilityNodeInfo())
                    try {
                        assertEquals("${target.title}, Presentation", node.contentDescription?.toString())
                        assertTrue(node.isVisibleToUser && node.isEnabled && node.isClickable)
                    } finally { @Suppress("DEPRECATION") node.recycle() }
                    assertTrue(opened.isEmpty())
                    press(activity, KeyEvent.KEYCODE_DPAD_CENTER)
                }
                awaitView(scenario) { opened.isNotEmpty() }
                scenario.onActivity { assertEquals(listOf(documents.last()), opened) }
                finalCaptionAndOpenVerified = true
                // Keep this mandatory coverage check, but do not let a missing transient
                // sample prevent the independent final-caption/accessibility/Enter checks.
                if (requireSettlingEdge) {
                    assertTrue("No completed D-pad transition sampled the settling focus-fill edge",
                        completedSettlingEdges.isNotEmpty())
                }
                traversalPassed = true
                publishTraversalEvidence()
            } catch (failure: Throwable) {
                try { captureLibraryWindow("failure-before-teardown", movingFailure = true) }
                catch (captureFailure: Throwable) { failure.addSuppressed(captureFailure) }
                try { publishTraversalEvidence() }
                catch (evidenceFailure: Throwable) { failure.addSuppressed(evidenceFailure) }
                throw failure
            } finally {
                scenario.onActivity {
                    removeKeyObserver?.invoke()
                    removeNavigationObservers?.invoke()
                    listenedLibrary?.removeRecyclerListener(recycler)
                    mountedHome?.release()
                }
            }
        }
        launchReaderTestActivity().use { scenario ->
            if (landscape) withOwnedLibraryLandscape(scenario) { traverseLibrary(scenario) }
            else traverseLibrary(scenario)
        }
    }

    private fun withOwnedLibraryLandscape(scenario: ActivityScenario<ReaderTestActivity>, action: () -> Unit) {
        var originalRequest = 0
        var originalConfiguration = 0
        var task = -1
        var display = -1
        fun verify(activity: ReaderTestActivity) {
            activity.verifyTestDisplay()
            check(activity.taskId == task && activity.window.decorView.display?.displayId == display)
        }
        fun awaitOrientation(request: Int, referenceConfiguration: Int) {
            val deadline = SystemClock.uptimeMillis() + 5000
            var lastObservation = "No orientation sample"
            do {
                var ready = false
                scenario.onActivity { activity ->
                    verify(activity)
                    val decor = activity.window.decorView
                    val observedRequest = activity.requestedOrientation
                    val observedConfiguration = activity.resources.configuration.orientation
                    val width = decor.width
                    val height = decor.height
                    val layoutPending = decor.isLayoutRequested
                    val attached = decor.isAttachedToWindow
                    val focused = decor.hasWindowFocus()
                    lastObservation = "request=$observedRequest configuration=$observedConfiguration " +
                        "width=$width height=$height layoutPending=$layoutPending attached=$attached focus=$focused"
                    ready = observedRequest == request && attached && focused &&
                        matchesRetryOrientation(request, referenceConfiguration, observedConfiguration,
                            width, height, layoutPending)
                }
                if (ready) return
                SystemClock.sleep(16)
            } while (SystemClock.uptimeMillis() < deadline)
            throw AssertionError("Owned Library orientation did not settle: request=$request " +
                "referenceConfiguration=$referenceConfiguration savedRequest=$originalRequest " +
                "savedConfiguration=$originalConfiguration last={$lastObservation}")
        }
        scenario.onActivity { activity ->
            activity.verifyTestDisplay()
            task = activity.taskId
            display = requireNotNull(activity.window.decorView.display).displayId
            originalRequest = activity.requestedOrientation
            originalConfiguration = activity.resources.configuration.orientation
        }
        var primary: Throwable? = null
        try {
            val landscape = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            scenario.onActivity { verify(it); it.requestedOrientation = landscape }
            awaitOrientation(landscape, android.content.res.Configuration.ORIENTATION_LANDSCAPE)
            action()
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            try {
                scenario.onActivity { verify(it); it.requestedOrientation = originalRequest }
                awaitOrientation(originalRequest, originalConfiguration)
            } catch (restore: Throwable) {
                primary?.addSuppressed(restore) ?: throw restore
            }
        }
    }

    private fun awaitView(scenario: ActivityScenario<ReaderTestActivity>,
        timeoutMessage: () -> String = { "Native home did not settle" }, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        var ready = false
        while (!ready && SystemClock.uptimeMillis() < deadline) {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity { ready = condition() }
            if (!ready) SystemClock.sleep(16)
        }
        if (!ready) fail(timeoutMessage())
    }
}
