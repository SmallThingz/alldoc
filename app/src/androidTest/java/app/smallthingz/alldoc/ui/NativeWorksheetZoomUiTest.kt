package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.SheetFrame
import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetInfo
import app.smallthingz.alldoc.engine.SheetRaster
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.state.SheetPosition
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeWorksheetZoomUiTest {
    @Test fun zoomPanAndOwnerSwitchKeepOnlyTheCurrentSheetPixels() {
        val sheets = listOf("Sheet A", "Sheet B").mapIndexed { index, name ->
            SheetGeometry(SheetInfo(index, name, 1000, 128, 20, 10, 15360.0, 28000.0))
        }
        val image = Bitmap.createBitmap(600, 600, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
        val frame = SheetFrame(image, SheetViewport(0, 0.0, 0.0, 1.0, 600, 600))
        val position = AtomicReference(SheetPosition(0))
        val requested = AtomicReference<SheetViewport?>()
        val requests = AtomicInteger()
        val settled = AtomicInteger()
        val style = NativeWorksheetView.Style(Color.WHITE, Color.LTGRAY, Color.BLACK, Color.GRAY, Color.BLUE, 12f, 500)
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var view: NativeWorksheetView
                var active = true
                var geometryReady = false
                var zooming = false
                val zoomAdmissions = mutableListOf<Boolean>()
                var doubleTapUpReturned = false
                val postDoubleTapUpAdmissions = mutableListOf<Boolean>()
                fun assertAdmittedZoom(label: String) {
                    assertTrue("$label must publish changed zoom", zoomAdmissions.isNotEmpty())
                    assertTrue("$label admission must precede every changed pose", zoomAdmissions.all { it })
                    assertFalse("$label must retire refinement deferral", zooming)
                    zoomAdmissions.clear()
                }
                val callbacks = NativeWorksheetView.Actions(
                    allowed = { active }, position = {
                        if (it.zoom != position.get().zoom) {
                            zoomAdmissions.add(zooming)
                            if (doubleTapUpReturned) postDoubleTapUpAdmissions.add(zooming)
                        }
                        position.set(it)
                    },
                    request = { request, _, _, _ -> requests.incrementAndGet(); requested.set(request); null },
                    viewport = { _, _ -> }, settled = { settled.incrementAndGet() }, direction = {}, tap = {},
                    reveal = { true }, select = { _, _, _ -> }, selection = { null }, selectionAnchor = { null },
                    selectionFocus = { null }, textOpen = { false }, copy = { false }, focus = {}, layout = { _, _ -> },
                    zooming = { zooming = it })
                fun bind() = view.bind(1L, if (geometryReady) sheets[position.get().sheet] else null,
                    position.get(), frame, null, null, null, active, true, null, false, style, callbacks)
                scenario.onActivity { activity ->
                    view = NativeWorksheetView(activity)
                    activity.setContentView(view)
                    bind()
                }
                await { onMain(scenario) { view.isAttachedToWindow && view.width > 0 && view.height > 0 } }
                assertNull("No request before geometry arrives", requested.get())
                scenario.onActivity { assertEquals("Loading", nativeTestStateDescription(view)) }
                scenario.onActivity { geometryReady = true; bind(); assertTrue(view.requestFocus()) }
                await { requested.get() != null }
                val original = requireNotNull(requested.get())
                assertTrue(key(scenario, view, KeyEvent.KEYCODE_DPAD_RIGHT))
                await { position.get().x > 0 }
                val right = position.get().x
                assertTrue(key(scenario, view, KeyEvent.KEYCODE_PAGE_DOWN))
                await { position.get().y > 0 }
                assertEquals(right, position.get().x, 0.000001)
                assertTrue(key(scenario, view, KeyEvent.KEYCODE_MOVE_HOME))
                await { position.get().x == 0.0 && position.get().y == 0.0 }
                val before = settled.get()
                pinch(scenario, view)
                await { settled.get() > before && position.get().zoom > 1.8f && (requested.get()?.scale ?: 0.0) > original.scale * 1.8 }
                assertEquals(0, position.get().sheet)
                scenario.onActivity { assertAdmittedZoom("Pinch"); position.set(SheetPosition(0)); bind() }
                await { position.get().zoom == 1f && requested.get()?.scale == original.scale }
                val beforeDouble = settled.get()
                doubleTap(scenario, view, afterSecondUp = {
                    doubleTapUpReturned = true
                    assertTrue("Second UP must retain the started animation's admission", zooming)
                })
                await { settled.get() > beforeDouble && position.get().zoom > 1.95f }
                assertEquals(2f, position.get().zoom, .01f)
                scenario.onActivity {
                    assertTrue("Exercise actual changed zoom frames after second UP", postDoubleTapUpAdmissions.isNotEmpty())
                    assertTrue("Post-UP animation must remain admitted", postDoubleTapUpAdmissions.all { it })
                    assertAdmittedZoom("Double tap")
                    doubleTapUpReturned = false
                    position.set(SheetPosition(0)); bind()
                }
                await { position.get().zoom == 1f && requested.get()?.scale == original.scale }
                scenario.onActivity {
                    val zoom = nativeTestAction(view, "Zoom in")
                    assertNotNull(zoom)
                    assertTrue(zoom!!.invoke())
                }
                await { position.get().zoom > 1.01f }
                scenario.onActivity { active = false; bind(); assertAdmittedZoom("Cancelled accessibility zoom") }
                val paused = position.get()
                val pausedRequests = requests.get()
                SystemClock.sleep(300)
                assertEquals("Inactive view cancels zoom animation", paused, position.get())
                assertEquals("Inactive view stops raster requests", pausedRequests, requests.get())
                scenario.onActivity { assertNull(nativeTestAction(view, "Zoom in")); active = true; bind() }
                val zoomBefore = position.get().zoom
                scenario.onActivity { assertTrue(requireNotNull(nativeTestAction(view, "Zoom in")).invoke()) }
                await { position.get().zoom > zoomBefore * 1.4f }
                scenario.onActivity {
                    assertTrue("Old pixels remain while zoom refinement is pending", magentaPixels(view) > 1000)
                    view.bind(1L, sheets[0], position.get(), frame, null, null, null, true, false,
                        "Temporarily unavailable", false, style, callbacks)
                    assertTrue("A render error retains the last good pixels", magentaPixels(view) > 1000)
                    assertTrue(nativeTestStateDescription(view).orEmpty().startsWith("Unavailable"))
                    bind()
                }
                val beforePan = position.get()
                pan(scenario, view)
                await { position.get().x > beforePan.x && position.get().y > beforePan.y }
                scenario.onActivity {
                    position.set(SheetPosition(1)); bind()
                    assertAdmittedZoom("Accessibility zoom before owner retirement")
                    assertEquals("Another sheet must never draw retained A pixels", 0, magentaPixels(view))
                    assertFalse(image.isRecycled)
                    view.release()
                }
                await { requested.get()?.sheet == 1 }
            }
        } finally { image.recycle() }
    }

    @Test fun pinchAdmissionStartsBeforeDemandAndEndsBeforeSinglePointerPan() = assertPinchAdmission(cancel = false)

    @Test fun cancelledPinchRetiresAdmissionWithoutAnotherPose() = assertPinchAdmission(cancel = true)

    private fun assertPinchAdmission(cancel: Boolean) {
        val geometry = SheetGeometry(SheetInfo(0, "Zoom admission", 1000, 128, 20, 10, 15360.0, 28000.0,
            showHeadings = false))
        val position = AtomicReference(SheetPosition(0))
        val events = mutableListOf<String>()
        var zooming = false
        var singlePointerPose: SheetPosition? = null
        val style = NativeWorksheetView.Style(Color.WHITE, Color.LTGRAY, Color.BLACK, Color.GRAY, Color.BLUE, 12f, 500)
        launchReaderTestActivity().use { scenario ->
            lateinit var view: NativeWorksheetView
            val callbacks = NativeWorksheetView.Actions(
                allowed = { true }, position = {
                    if (it.zoom != position.get().zoom) {
                        assertTrue("Zoom admission precedes changed pose/demand", zooming)
                        events.add("pose")
                    }
                    position.set(it)
                }, request = { _, _, _, _ -> null }, viewport = { _, _ -> }, settled = {},
                direction = {}, tap = {}, reveal = { false }, select = { _, _, _ -> },
                selection = { null }, selectionAnchor = { null }, selectionFocus = { null },
                textOpen = { false }, copy = { false }, focus = {}, layout = { _, _ -> },
                zooming = { zooming = it; events.add("zoom:$it") })
            scenario.onActivity { activity ->
                view = NativeWorksheetView(activity)
                activity.setContentView(view)
                view.bind(1L, geometry, position.get(), null, null, null, null, true, false, null, false, style, callbacks)
            }
            await { onMain(scenario) { view.isShown && view.width > 0 && view.height > 0 } }
            pinch(scenario, view, cancel = cancel, continuePan = !cancel, afterPointerUp = {
                assertFalse("One-finger continuation cannot inherit zoom deferral", zooming)
                singlePointerPose = position.get()
            })
            scenario.onActivity {
                assertTrue(events.contains("pose"))
                if (!cancel) {
                    val prior = requireNotNull(singlePointerPose)
                    assertNotEquals("One-finger MOVE must still pan", prior.x, position.get().x)
                    assertEquals(prior.zoom, position.get().zoom)
                }
                assertEquals(listOf("zoom:true", "zoom:false"), events.filter { it.startsWith("zoom:") })
                assertFalse(zooming)
                view.cancelMotion()
                assertEquals("Cancellation after retirement is idempotent", 2, events.count { it.startsWith("zoom:") })
                view.release()
            }
        }
    }

    @Test fun reactivatedWorksheetReadmitsUnchangedRasterDemand() {
        val geometry = SheetGeometry(SheetInfo(0, "Resume", 1000, 128, 20, 10, 15360.0, 28000.0, showHeadings = false))
        val style = NativeWorksheetView.Style(Color.WHITE, Color.LTGRAY, Color.BLACK, Color.GRAY, Color.BLUE, 12f, 500)
        val requests = AtomicInteger()
        launchReaderTestActivity().use { scenario ->
            lateinit var view: NativeWorksheetView
            val callbacks = NativeWorksheetView.Actions(
                allowed = { true }, position = {}, request = { _, _, _, _ -> requests.incrementAndGet(); null },
                viewport = { _, _ -> }, settled = {}, direction = {}, tap = {}, reveal = { false },
                select = { _, _, _ -> }, selection = { null }, selectionAnchor = { null }, selectionFocus = { null },
                textOpen = { false }, copy = { false }, focus = {}, layout = { _, _ -> })
            fun bind(active: Boolean) = view.bind(1L, geometry, SheetPosition(0), null, null, null, null,
                active, false, null, false, style, callbacks)
            scenario.onActivity { activity ->
                view = NativeWorksheetView(activity); activity.setContentView(view); bind(true)
            }
            await { requests.get() > 0 }
            scenario.onActivity {
                bind(false)
                val before = requests.get()
                bind(false)
                assertEquals(before, requests.get())
                bind(true)
                assertEquals("Active owner needs one wake despite identical pose", before + 1, requests.get())
                bind(true)
                assertEquals("Ordinary identical binds still deduplicate", before + 1, requests.get())
                view.release()
            }
        }
    }

    @Test fun reentrantPinchBeginCannotMoveReplacementOwner() = assertReentrantPinchOwner(replaceOnBegin = true)

    @Test fun reentrantPinchEndCannotSettleReplacementOwner() = assertReentrantPinchOwner(replaceOnBegin = false)

    @Test fun reentrantAnimatedZoomBeginCannotMoveReplacementOwner() =
        assertReentrantPinchOwner(replaceOnBegin = true, animatedZoom = true)

    @Test fun reentrantAnimatedZoomEndCannotSettleReplacementOwner() =
        assertReentrantPinchOwner(replaceOnBegin = false, animatedZoom = true)

    @Test fun reentrantDoubleTapZoomBeginCannotMoveReplacementOwner() =
        assertReentrantPinchOwner(replaceOnBegin = true, doubleTapZoom = true)

    private fun assertReentrantPinchOwner(replaceOnBegin: Boolean, animatedZoom: Boolean = false,
        doubleTapZoom: Boolean = false) {
        val geometry = SheetGeometry(SheetInfo(0, "Owner", 1000, 128, 20, 10, 15360.0, 28000.0, showHeadings = false))
        val style = NativeWorksheetView.Style(Color.WHITE, Color.LTGRAY, Color.BLACK, Color.GRAY, Color.BLUE, 12f, 500)
        val replacement = SheetPosition(0, 100.0, 100.0)
        val successorPoses = AtomicInteger()
        val successorSettles = AtomicInteger()
        var replaced = false
        launchReaderTestActivity().use { scenario ->
            lateinit var view: NativeWorksheetView
            val successor = NativeWorksheetView.Actions(
                allowed = { true }, position = { successorPoses.incrementAndGet() },
                request = { _, _, _, _ -> null }, viewport = { _, _ -> },
                settled = { successorSettles.incrementAndGet() }, direction = {}, tap = {}, reveal = { false },
                select = { _, _, _ -> }, selection = { null }, selectionAnchor = { null }, selectionFocus = { null },
                textOpen = { false }, copy = { false }, focus = {}, layout = { _, _ -> })
            val original = successor.copy(position = {}, settled = {}, zooming = { moving ->
                if (!replaced && moving == replaceOnBegin) {
                    replaced = true
                    view.bind(2L, geometry, replacement, null, null, null, null, true, false, null, false, style, successor)
                }
            })
            scenario.onActivity { activity ->
                view = NativeWorksheetView(activity)
                activity.setContentView(view)
                view.bind(1L, geometry, SheetPosition(0), null, null, null, null, true, false, null, false, style, original)
            }
            await { onMain(scenario) { view.isShown && view.width > 0 } }
            if (animatedZoom) {
                scenario.onActivity { requireNotNull(nativeTestAction(view, "Zoom in")).invoke() }
                await { onMain(scenario) { replaced } }
            } else if (doubleTapZoom) {
                doubleTap(scenario, view)
                await { onMain(scenario) { replaced } }
            } else pinch(scenario, view)
            scenario.onActivity {
                assertTrue("Must cross the synchronous owner-replacement boundary", replaced)
                assertEquals("Old gesture must not update the successor pose", 0, successorPoses.get())
                assertEquals("Old finish must not settle the successor", 0, successorSettles.get())
                view.release()
            }
        }
    }

    @Test fun restartingAnimatedZoomCannotCrossZoomEndOwnerReplacement() =
        assertAnimatedZoomRestartOwner(replaceFromSettlement = false)

    @Test fun restartingAnimatedZoomCannotCrossSettledOwnerReplacement() =
        assertAnimatedZoomRestartOwner(replaceFromSettlement = true)

    private fun assertAnimatedZoomRestartOwner(replaceFromSettlement: Boolean) {
        val geometry = SheetGeometry(SheetInfo(0, "Restart owner", 1000, 128, 20, 10,
            15360.0, 28000.0, showHeadings = false))
        val style = NativeWorksheetView.Style(Color.WHITE, Color.LTGRAY, Color.BLACK, Color.GRAY, Color.BLUE, 12f, 500)
        val replacement = SheetPosition(0, 100.0, 120.0, 1.25f)
        val successorPoses = AtomicInteger()
        val successorSettles = AtomicInteger()
        val successorZoomBegins = AtomicInteger()
        val firstPose = AtomicReference(SheetPosition(0))
        val observedFrames = AtomicInteger()
        val observed = java.util.concurrent.CountDownLatch(1)
        var observationStart = 0L
        var zooming = false
        var armed = false
        var replaced = false
        var restartAccepted = true
        launchReaderTestActivity().use { scenario ->
            lateinit var view: NativeWorksheetView
            val frames = object : Runnable {
                override fun run() {
                    observedFrames.incrementAndGet()
                    if (observedFrames.get() < 4 || SystemClock.uptimeMillis() - observationStart < 350L)
                        view.postOnAnimation(this)
                    else observed.countDown()
                }
            }
            val successor = NativeWorksheetView.Actions(
                allowed = { true }, position = { successorPoses.incrementAndGet() },
                request = { _, _, _, _ -> null }, viewport = { _, _ -> },
                settled = { successorSettles.incrementAndGet() }, direction = {}, tap = {}, reveal = { false },
                select = { _, _, _ -> }, selection = { null }, selectionAnchor = { null }, selectionFocus = { null },
                textOpen = { false }, copy = { false }, focus = {}, layout = { _, _ -> },
                zooming = { if (it) successorZoomBegins.incrementAndGet() })
            fun replaceOwner() {
                if (!armed || replaced) return
                replaced = true
                // Same geometry isolates owner/revision guarding from the geometry recheck.
                view.bind(2L, geometry, replacement, null, null, null, null, true, false, null, false, style, successor)
            }
            val original = successor.copy(
                position = { firstPose.set(it) },
                settled = { if (replaceFromSettlement) replaceOwner() },
                zooming = { moving ->
                    zooming = moving
                    if (!moving && !replaceFromSettlement) replaceOwner()
                })
            scenario.onActivity { activity ->
                view = NativeWorksheetView(activity)
                activity.setContentView(view)
                view.bind(1L, geometry, SheetPosition(0), null, null, null, null, true, false, null, false, style, original)
            }
            try {
                await { onMain(scenario) { view.isShown && view.width > 0 && view.height > 0 } }
                scenario.onActivity {
                    assertTrue(requireNotNull(nativeTestAction(view, "Zoom in")).invoke())
                    // Inspect only the application-owned field; drive the real started
                    // ValueAnimator through its public API, never synthesize a pose/dirty flag.
                    val animationField = NativeWorksheetView::class.java.getDeclaredField("animation").apply { isAccessible = true }
                    val first = checkNotNull(animationField.get(view) as? android.animation.ValueAnimator)
                    assertTrue("First actual animation must be live and admitted", first.isStarted && zooming)
                    first.currentPlayTime = 110L
                    assertSame(first, animationField.get(view))
                    assertTrue("Restart must cancel dirty live motion", first.isStarted && zooming &&
                        firstPose.get().zoom > 1f && firstPose.get().zoom < 1.5f)
                    armed = true
                    restartAccepted = requireNotNull(nativeTestAction(view, "Zoom in")).invoke()
                    assertTrue("The selected cancellation callback must actually replace A with B", replaced)
                    observationStart = SystemClock.uptimeMillis()
                    view.postOnAnimation(frames)
                }
                assertTrue("Observe subsequent frames before checking successor ownership",
                    observed.await(5, java.util.concurrent.TimeUnit.SECONDS))
                scenario.onActivity {
                    assertTrue(observedFrames.get() >= 4)
                    assertEquals("Old restart cannot admit zoom under the successor", 0, successorZoomBegins.get())
                    assertEquals("Old restart cannot publish successor poses on later frames", 0, successorPoses.get())
                    assertEquals("Old restart cannot settle the successor", 0, successorSettles.get())
                    assertFalse("Retired request must reject its restart", restartAccepted)
                    assertNull(NativeWorksheetView::class.java.getDeclaredField("animation").apply {
                        isAccessible = true
                    }.get(view))
                }
            } finally {
                scenario.onActivity { view.removeCallbacks(frames); view.release() }
            }
        }
    }

    @Test fun publishedZoomFallbackTracksPanAndRefinementReplacesIt() {
        val geometry = SheetGeometry(SheetInfo(0, "Sheet", 1000, 128, 20, 10, 15360.0, 28000.0,
            showHeadings = false))
        val old = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
        val refined = Bitmap.createBitmap(48, 96, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.CYAN) }
        val output = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        val style = NativeWorksheetView.Style(Color.WHITE, Color.LTGRAY, Color.BLACK, Color.GRAY, Color.BLUE, 12f, 500)
        val actions = NativeWorksheetView.Actions(
            allowed = { true }, position = {}, request = { _, _, _, _ -> null }, viewport = { _, _ -> },
            settled = {}, direction = {}, tap = {}, reveal = { true }, select = { _, _, _ -> },
            selection = { null }, selectionAnchor = { null }, selectionFocus = { null },
            textOpen = { false }, copy = { false }, focus = {}, layout = { _, _ -> })
        try {
            launchReaderTestActivity().use { scenario ->
                scenario.onActivity { activity ->
                    val view = NativeWorksheetView(activity)
                    view.layout(0, 0, 96, 96)
                    val scale = worksheetScale(1f, activity.resources.displayMetrics.density.toDouble())
                    val zoomScale = worksheetScale(2f, activity.resources.displayMetrics.density.toDouble())
                    val start = SheetPosition(0)
                    val moved = SheetPosition(0, 32.0 / scale, 16.0 / scale, 2f)
                    val oldViewport = SheetViewport(0, 0.0, 0.0, scale, 96, 96)
                    val refinedViewport = SheetViewport(0, moved.x + 24.0 / zoomScale, moved.y, zoomScale, 48, 96)
                    val outOfClip = refinedViewport.copy(x = moved.x + 80.0 / zoomScale)
                    val published = SheetFrame(refined, refinedViewport,
                        listOf(SheetRaster(refined, refinedViewport), SheetRaster(refined, outOfClip)))
                    fun bind(key: Long, pose: SheetPosition, pixels: SheetFrame?, loading: Boolean = false) =
                        view.bind(key, geometry, pose, pixels, null, null, null, true, loading, null, false, style, actions)
                    try {
                        val fallback = SheetFrame(old, oldViewport)
                        bind(1L, start, fallback)
                        bind(1L, moved, fallback, loading = true)
                        view.draw(Canvas(output))
                        assertEquals(Color.MAGENTA, output.getPixel(12, 40))
                        assertEquals(Color.MAGENTA, output.getPixel(76, 40))

                        bind(1L, moved, published)
                        view.draw(Canvas(output))
                        assertEquals(Color.WHITE, output.getPixel(12, 40))
                        assertEquals(Color.CYAN, output.getPixel(48, 40))
                        assertEquals(Color.CYAN, output.getPixel(88, 40))

                        val draws = mutableListOf<Bitmap>()
                        val dirtyCanvas = object : Canvas(output) {
                            override fun drawBitmap(bitmap: Bitmap, src: Rect?, dst: RectF, paint: Paint?) {
                                draws.add(bitmap)
                                super.drawBitmap(bitmap, src, dst, paint)
                            }
                        }
                        dirtyCanvas.clipRect(30, 30, 40, 50)
                        view.draw(dirtyCanvas)
                        assertEquals(listOf(refined), draws)

                        bind(1L, moved, null, loading = true)
                        view.draw(Canvas(output))
                        assertEquals(Color.WHITE, output.getPixel(48, 40))
                        assertFalse(old.isRecycled)
                        assertFalse(refined.isRecycled)
                    } finally {
                        view.release()
                    }
                }
            }
        } finally {
            old.recycle()
            refined.recycle()
            output.recycle()
        }
    }

    @Test fun synchronousSameOwnerBindSupersedesReturnFromUnchangedRequest() {
        assertSynchronousBindWins(reboundOwner = 1L, expectedRequests = 1)
    }

    @Test fun synchronousDifferentOwnerBindRejectsPreviousOwnersPixels() {
        assertSynchronousBindWins(reboundOwner = 2L, expectedRequests = 2)
    }

    @Test fun synchronousSelectionRevisionBindReissuesDemandAndRejectsPreviousPixels() {
        assertSynchronousBindWins(reboundOwner = 1L, expectedRequests = 2, reboundSelectionRevision = 1L)
    }

    private fun assertSynchronousBindWins(reboundOwner: Long, expectedRequests: Int,
        reboundSelectionRevision: Long = 0L) {
        val geometry = SheetGeometry(SheetInfo(0, "Sheet", 1000, 128, 20, 10, 15360.0, 28000.0,
            showHeadings = false))
        val pose = SheetPosition(0)
        val style = NativeWorksheetView.Style(Color.WHITE, Color.LTGRAY, Color.BLACK, Color.GRAY, Color.BLUE, 12f, 500)
        val stale = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
        val newer = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.CYAN) }
        val output = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var view: NativeWorksheetView
                scenario.onActivity { activity ->
                    view = NativeWorksheetView(activity)
                    activity.setContentView(view)
                }
                await { onMain(scenario) { view.isAttachedToWindow && view.isShown } }
                scenario.onActivity { activity ->
                    view.layout(0, 0, 64, 64)
                    val scale = worksheetScale(pose.zoom, activity.resources.displayMetrics.density.toDouble())
                    val viewport = SheetViewport(pose.sheet, pose.x, pose.y, scale, 64, 64)
                    val staleFrame = SheetFrame(stale, viewport)
                    val newerFrame = SheetFrame(newer, viewport)
                    lateinit var actions: NativeWorksheetView.Actions
                    fun bind(owner: Long, frame: SheetFrame?, selectionRevision: Long = 0L) =
                        view.bind(owner, geometry, pose, frame, null, null, null, true, false, null, false, style, actions,
                            selectionRevision = selectionRevision)

                    var requests = 0
                    var firstRequest: Pair<SheetViewport, SheetViewport>? = null
                    actions = NativeWorksheetView.Actions(
                        allowed = { true }, position = {},
                        request = { padded, visible, _, _ ->
                            requests++
                            val request = padded to visible
                            if (requests == 1) {
                                firstRequest = request
                                bind(reboundOwner, newerFrame, reboundSelectionRevision)
                                staleFrame
                            } else {
                                assertEquals("Rebind keeps the same viewport request", firstRequest, request)
                                null
                            }
                        },
                        viewport = { _, _ -> }, settled = {}, direction = {}, tap = {}, reveal = { true },
                        select = { _, _, _ -> }, selection = { null }, selectionAnchor = { null },
                        selectionFocus = { null }, textOpen = { false }, copy = { false }, focus = {}, layout = { _, _ -> })
                    try {
                        bind(1L, null)
                        assertEquals(expectedRequests, requests)
                        view.draw(Canvas(output))
                        assertEquals("Synchronous bind must win over the stale return", Color.CYAN, output.getPixel(32, 32))
                        repeat(4) { bind(reboundOwner, newerFrame, reboundSelectionRevision) }
                        assertEquals("Repeated binds of the accepted revision must not request again", expectedRequests, requests)
                        view.draw(Canvas(output))
                        assertEquals(Color.CYAN, output.getPixel(32, 32))
                    } finally {
                        view.release()
                    }
                }
            }
        } finally {
            stale.recycle()
            newer.recycle()
            output.recycle()
        }
    }

    private fun onMain(scenario: ActivityScenario<ReaderTestActivity>, block: () -> Boolean): Boolean {
        var result = false
        scenario.onActivity { result = block() }
        return result
    }
    private fun key(scenario: ActivityScenario<ReaderTestActivity>, view: NativeWorksheetView, code: Int): Boolean {
        var handled = false
        scenario.onActivity {
            handled = view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        }
        return handled
    }
    private fun magentaPixels(view: NativeWorksheetView): Int {
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        return try {
            view.draw(Canvas(bitmap))
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            pixels.count { it == Color.MAGENTA }
        } finally { bitmap.recycle() }
    }
    private fun pinch(scenario: ActivityScenario<ReaderTestActivity>, view: NativeWorksheetView,
        cancel: Boolean = false, continuePan: Boolean = false, afterPointerUp: () -> Unit = {}) {
        val start = SystemClock.uptimeMillis()
        val properties = Array(2) { index -> MotionEvent.PointerProperties().apply { id = index; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        fun send(action: Int, count: Int, progress: Float) = scenario.onActivity {
            val coords = Array(2) { index -> MotionEvent.PointerCoords().apply {
                val distance = view.width * (.08f + .16f * progress)
                x = view.width / 2f + if (index == 0) -distance else distance
                y = view.height / 2f; pressure = 1f; size = 1f
            } }
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, count, properties, coords,
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            try { view.dispatchTouchEvent(event) } finally { event.recycle() }
        }
        send(MotionEvent.ACTION_DOWN, 1, 0f)
        send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, 0f)
        repeat(18) { SystemClock.sleep(16); send(MotionEvent.ACTION_MOVE, 2, (it + 1f) / 18f) }
        if (cancel) send(MotionEvent.ACTION_CANCEL, 2, 1f)
        else {
            send(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, 1f)
            scenario.onActivity { afterPointerUp() }
            if (continuePan) send(MotionEvent.ACTION_MOVE, 1, .5f)
            send(MotionEvent.ACTION_UP, 1, if (continuePan) .5f else 1f)
        }
    }
    private fun doubleTap(scenario: ActivityScenario<ReaderTestActivity>, view: NativeWorksheetView,
        afterSecondUp: () -> Unit = {}) {
        repeat(2) { index ->
            scenario.onActivity {
                val now = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(now, now, action, view.width / 2f, view.height / 2f, 0)
                    try { view.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                if (index == 1) afterSecondUp()
            }
            if (index == 0) SystemClock.sleep(80)
        }
    }
    private fun pan(scenario: ActivityScenario<ReaderTestActivity>, view: NativeWorksheetView) {
        val start = SystemClock.uptimeMillis()
        fun send(action: Int, progress: Float) = scenario.onActivity {
            val fraction = .7f - .35f * progress
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action,
                view.width * fraction, view.height * fraction, 0)
            try { view.dispatchTouchEvent(event) } finally { event.recycle() }
        }
        send(MotionEvent.ACTION_DOWN, 0f)
        repeat(12) { SystemClock.sleep(20); send(MotionEvent.ACTION_MOVE, (it + 1f) / 12f) }
        send(MotionEvent.ACTION_UP, 1f)
    }
    private fun await(ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 8000
        while (SystemClock.uptimeMillis() < deadline) {
            if (ready()) return
            SystemClock.sleep(25)
        }
        fail("Worksheet did not settle")
    }
}
