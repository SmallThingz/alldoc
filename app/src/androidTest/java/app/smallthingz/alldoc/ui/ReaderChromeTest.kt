package app.smallthingz.alldoc.ui

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ContextWrapper
import android.app.UiAutomation
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.view.Display
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.net.Uri
import android.os.IBinder
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inspector.WindowInspector
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.MainActivity
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import org.json.JSONObject
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.ViewportState
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.util.UUID
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import smallthingz.ui.components.NativeActionSheet
import smallthingz.ui.components.NativeSurface

@RunWith(AndroidJUnit4::class)
class ReaderChromeTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun explicitTextViewPersistsSearchReplacesTheTopBarAndReaderActionsStayAtTheBottom() {
        val file = File(instrumentation.targetContext.cacheDir, "reader-views-${UUID.randomUUID()}.fb2")
        file.writeText("<FictionBook><body><section><p>" + UUID.randomUUID().toString() + "\n" + (0 until 160).joinToString("\n") { "AllDoc reader view line $it" } + "</p></section></body></FictionBook>")
        try { withReader(file) { scenario, frames, markOwnedHome ->
            phase(scenario, frames, "open-fb2")
            open(scenario, file)
            var minimumTarget = 0f
            scenario.onActivity { it.verifyTestDisplay(); minimumTarget = 48f * it.resources.displayMetrics.density }
            var chrome = emptyList<Rect>()
            await {
                val visible = listOfNotNull(bounds(scenario, "Document pages")) +
                    listOf("Reading appearance", "Export", "File info").mapNotNull { actionBounds(scenario, it) }
                if (visible.size != 4 || visible[2].width() < minimumTarget - 2f ||
                    visible[2].height() < minimumTarget - 2f) false
                else { chrome = visible; true }
            }
            val (area, dockAction, export, title) = chrome
            assertTrue(dockAction.centerY() > area.centerY())
            assertNull("The reader has no windowed-mode toggle", bounds(scenario, "Full screen"))
            assertNull("The reader has no fullscreen-exit toggle", bounds(scenario, "Exit full screen"))
            assertTrue(export.centerY() > area.centerY())
            assertTrue("Export must fit inside the reading surface", area.contains(export))
            assertFalse("The filename must leave space for Export", Rect.intersects(title, export))
            await {
                var immersive = false
                scenario.onActivity { it.verifyTestDisplay();
                    val insets = ViewCompat.getRootWindowInsets(it.window.decorView)
                    immersive = insets != null && !insets.isVisible(WindowInsetsCompat.Type.systemBars())
                }
                immersive
            }
            phase(scenario, frames, "overlay-hide")
            assertNotNull("Controls remain visible without a tap", actionBounds(scenario, "Export"))
            assertEquals("Chrome preserves the document viewport", area, bounds(scenario, "Document pages"))
            click(scenario, "Reading view")
            await { listOf("Normal", "Present", "Text").all { bounds(scenario, it) != null } }
            phase(scenario, frames, "choose-text")
            click(scenario, "Text")
            await { model(scenario) { it.textMode && !it.textLoading } && bounds(scenario, "Home") != null }
            scenario.onActivity { it.verifyTestDisplay(); ViewModelProvider(it)[ReaderModel::class.java].flushDocumentState() }
            phase(scenario, frames, "home-from-text")
            markOwnedHome()
            click(scenario, "Home")
            await { model(scenario) { !it.readerVisible && it.textMode } && bounds(scenario, "Library") != null }
            phase(scenario, frames, "reopen-text")
            open(scenario, file, text = true)
            assertTrue("Returning to Library must preserve the explicit Text preference", model(scenario) { it.textMode })
            assertNotNull("Text view keeps direct Library navigation", bounds(scenario, "Home"))
            phase(scenario, frames, "return-pages")
            click(scenario, "Reading view")
            await { bounds(scenario, "Normal") != null }
            click(scenario, "Normal")
            await { model(scenario) { !it.textMode } && bounds(scenario, "Document pages") != null }
            open(scenario, file)
            phase(scenario, frames, "open-search")
            click(scenario, "Find")
            await { bounds(scenario, "Close search") != null && bounds(scenario, "Find in document") != null }
            assertNull("Search replaces the normal top actions", bounds(scenario, "Export"))
            val search = requireNotNull(bounds(scenario, "Find in document"))
            assertTrue("Search occupies the top of the reading surface", search.top < area.top + area.height() / 4)
            phase(scenario, frames, "close-search")
            click(scenario, "Close search")
            await { bounds(scenario, "Export") != null && bounds(scenario, "Find in document") == null }
            assertTrue(model(scenario) { !it.textMode })
        } } finally { file.delete() }
    }

    @Test fun searchTransitionsFromStableRasterWithoutSemanticPolling() {
        val file = File(instrumentation.targetContext.cacheDir, "reader-settled-search-${UUID.randomUUID()}.fb2")
        file.writeText("<FictionBook><body><section><p>" + UUID.randomUUID().toString() + "\n" + (0 until 160).joinToString("\n") { "AllDoc reader view line $it" } + "</p></section></body></FictionBook>")
        try { withReader(file) { scenario, frames, _ ->
            phase(scenario, frames, "prepare-settled-search")
            open(scenario, file)
            awaitStableSearchRaster(scenario)
            val openSearch = captureAction(scenario, "Find")
            observeSearchWindow(scenario, frames, "stable-search-open", openSearch)
            phase(scenario, frames, "inspect-search-open")
            assertTrue(model(scenario) { it.textMode && !it.textLoading && it.error == null })
            assertNotNull("Search must be ready after its observation window", bounds(scenario, "Find in document"))
            val closeSearch = captureAction(scenario, "Close search")
            observeSearchWindow(scenario, frames, "stable-search-close", closeSearch)
            phase(scenario, frames, "inspect-search-close")
            assertTrue(model(scenario) { !it.textMode && it.error == null })
            assertNotNull("Reader actions must return after Search closes", bounds(scenario, "Export"))
            assertNull("Search must close within its observation window", bounds(scenario, "Find in document"))
        } } finally { file.delete() }
    }

    private fun awaitStableSearchRaster(scenario: ActivityScenario<MainActivity>) {
        val taskFields = listOf("rendering", "detailing").map {
            ReaderModel::class.java.getDeclaredField(it).apply { isAccessible = true }
        }
        val renderWork = ReaderModel::class.java.getDeclaredMethod("getRenderWork").apply { isAccessible = true }
        val taskChecks = ArrayList<Pair<Any, java.lang.reflect.Method>>(2)
        var previous: List<Any?>? = null
        var stableSince = 0L
        val end = SystemClock.uptimeMillis() + 5_000
        while (SystemClock.uptimeMillis() < end) {
            var snapshot: List<Any?>? = null
            scenario.onActivity { activity ->
                activity.verifyTestDisplay()
                val reader = ViewModelProvider(activity)[ReaderModel::class.java]
                assertNull(reader.error)
                if (taskChecks.isEmpty()) taskFields.forEach { field ->
                    val task = checkNotNull(field.get(reader))
                    taskChecks += task to task.javaClass.getDeclaredMethod("getRunning").apply { isAccessible = true }
                }
                val image = reader.pageImages[reader.page]
                val view = activity.window.decorView
                if (!reader.loading && !reader.pageLoading && !reader.textMode && !reader.textLoading &&
                    image != null && !image.bitmap.isRecycled && view.isLaidOut &&
                    renderWork.invoke(reader) == null && taskChecks.all { (task, running) -> running.invoke(task) == false }) {
                    snapshot = listOf(reader.documentId, reader.page, reader.anchorPage, reader.pageFraction,
                        reader.pagePositionRevision, reader.viewport, image, image.bitmap,
                        reader.pageDetails[reader.page], view.width, view.height)
                }
            }
            val now = SystemClock.uptimeMillis()
            if (snapshot == null || snapshot != previous) stableSince = now
            else if (now - stableSince >= 200) return
            previous = snapshot
            SystemClock.sleep(25)
        }
        fail("Current raster and viewport did not reach the stable Search baseline")
    }

    private fun captureAction(scenario: ActivityScenario<MainActivity>, label: String): () -> Boolean {
        var action: (() -> Boolean)? = null
        visit(scenario) { node, ancestors ->
            if (matches(node, label)) action = actionOwner(node, ancestors)?.let { owner -> { owner.performAction(AccessibilityNodeInfo.ACTION_CLICK) } }
            action != null
        }
        return requireNotNull(action) { "Missing enabled action: $label" }
    }

    private fun observeSearchWindow(scenario: ActivityScenario<MainActivity>, frames: OwnedWindowFrameMetrics,
        name: String, action: () -> Boolean,
    ) {
        var started = 0L
        scenario.onActivity { activity ->
            activity.verifyTestDisplay()
            frames.mark(name)
            started = SystemClock.uptimeMillis()
        }
        assertTrue("The captured Search action must be accepted", action())
        // Keep the driver quiet inside this fixed observation window, including synchronous action time.
        val remaining = 600 - (SystemClock.uptimeMillis() - started)
        if (remaining > 0) SystemClock.sleep(remaining)
    }

    @Test fun savedVisualPreviewsTogglePageViewsWithoutAnExtraPanel() {
        val persistence = ReaderActivityPersistenceRule()
        val description = Description.createTestDescription(ReaderChromeTest::class.java,
            "savedVisualPreviewsTogglePageViewsWithoutAnExtraPanel")
        persistence.apply(object : Statement() {
            override fun evaluate() = verifySavedVisualPreview(persistence)
        }, description).evaluate()
    }

    private fun verifySavedVisualPreview(persistence: ReaderActivityPersistenceRule) {
        lateinit var file: File
        lateinit var sourceHash: ByteArray
        persistence.runOrdinaryFullscreen { scenario ->
            // Keep the generated archive and any history inside the method's private store.
            file = File(persistence.context.cacheDir, "reader-preview-${UUID.randomUUID()}.key")
            val preview = Bitmap.createBitmap(120, 80, Bitmap.Config.ARGB_8888)
            try {
                preview.eraseColor(Color.BLUE)
                java.util.zip.ZipOutputStream(file.outputStream()).use { zip ->
                    zip.putNextEntry(java.util.zip.ZipEntry("QuickLook/Thumbnail.jpg"))
                    assertTrue(preview.compress(Bitmap.CompressFormat.JPEG, 90, zip))
                    zip.closeEntry()
                    zip.putNextEntry(java.util.zip.ZipEntry("qa/nonce.txt"))
                    zip.write(UUID.randomUUID().toString().toByteArray(Charsets.US_ASCII))
                    zip.closeEntry()
                }
            } finally { preview.recycle() }
            sourceHash = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            val deadline = SystemClock.uptimeMillis() + 21_000
            val uri = Uri.fromFile(file)
            var previous = -1L
            withOrdinaryPreviewModel(scenario) { reader ->
                previous = reader.documentId
                reader.open(uri)
            }
            var epoch = -1L
            await(deadline, "JPEG preview did not open") {
                withOrdinaryPreviewModel(scenario) { reader ->
                    assertNull(reader.error)
                    val info = reader.info
                    if (reader.documentId > previous && reader.source == uri && reader.currentTitle == file.name &&
                        reader.readerVisible && !reader.loading && !reader.textMode && info != null) {
                        assertEquals("key", info.format)
                        assertEquals("EMBEDDED_PREVIEW_ONLY", info.fidelity)
                        assertEquals(1, info.pageCount)
                        assertFalse(info.textAvailable)
                        assertFalse(info.supportsPointSelection)
                        epoch = reader.documentId
                        reader.choosePageView(false)
                    }
                }
                epoch >= 0
            }
            withPreviewAccessibility { automation ->
                val windows = OrdinaryPreviewWindows(scenario, automation)
                await(deadline, "JPEG reading window did not mount") { windows.readerMounted() }
                verifyJpegPreview(scenario, file, epoch, deadline, horizontal = false, longPress = true)

                await(deadline, "Could not open the JPEG view and zoom sheet") { windows.openViewAndZoom() }
                await(deadline, "Could not select Present in the JPEG view and zoom sheet") {
                    windows.selectViewMode("Present")
                }
                await(deadline, "JPEG Present did not settle after sheet dismissal") {
                    var present = false
                    withOrdinaryPreviewModel(scenario) { reader ->
                        present = reader.documentId == epoch && reader.horizontalPages
                    }
                    present && windows.readerWithoutViewChooser()
                }
                verifyJpegPreview(scenario, file, epoch, deadline, horizontal = true, longPress = true)

                await(deadline, "Could not reopen the JPEG view and zoom sheet") { windows.openViewAndZoom() }
                await(deadline, "Could not select Normal in the JPEG view and zoom sheet") {
                    windows.selectViewMode("Normal")
                }
                await(deadline, "JPEG view and zoom sheet remained open after choosing Normal") {
                    windows.readerWithoutViewChooser()
                }
                verifyJpegPreview(scenario, file, epoch, deadline, horizontal = false, longPress = false)

                // This is the File info dialog, separate from the preceding document selection checks.
                await(deadline, "Could not open JPEG File info") { windows.openFileInfo() }
                await(deadline, "Selectable KEY metadata did not mount in File info") {
                    windows.hasSelectablePreviewMetadata()
                }
            }
        }
        assertArrayEquals("Preview interactions must preserve the original archive", sourceHash,
            MessageDigest.getInstance("SHA-256").digest(file.readBytes()))
    }

    @Test fun savedJpegPreviewKeepsAuthoredColorsInDarkFitAndZoom() {
        val persistence = ReaderActivityPersistenceRule()
        val description = Description.createTestDescription(ReaderChromeTest::class.java,
            "savedJpegPreviewKeepsAuthoredColorsInDarkFitAndZoom")
        persistence.apply(object : Statement() {
            override fun evaluate() = verifyDarkJpegZoom(persistence)
        }, description).evaluate()
    }

    private data class DarkJpegFrame(val preview: PreviewFrame, val left: Rect, val right: Rect,
        val capture: Rect)

    private fun verifyDarkJpegZoom(persistence: ReaderActivityPersistenceRule) {
        val appearance = AppAppearance(AppTheme.DARK, paper = false, tint = false)
        val settings = ThemeSettings(ReadingMode.ADAPTIVE, paper = false, tint = false)
        val fractions = listOf(.42f, .58f)
        fun digest(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
        fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
        persistence.runOrdinaryFullscreen { scenario ->
            val file = File(persistence.context.cacheDir, "reader-dark-jpeg-${UUID.randomUUID()}.key")
            val jpeg = java.io.ByteArrayOutputStream()
            val original = Bitmap.createBitmap(1200, 800, Bitmap.Config.ARGB_8888)
            try {
                original.eraseColor(Color.rgb(20, 60, 234))
                android.graphics.Canvas(original).drawRect(600f, 0f, 1200f, 800f,
                    android.graphics.Paint().apply { color = Color.rgb(234, 150, 22) })
                assertTrue(original.compress(Bitmap.CompressFormat.JPEG, 94, jpeg))
            } finally { original.recycle() }
            val encoded = jpeg.toByteArray()
            java.util.zip.ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry("QuickLook/Thumbnail.jpg"))
                zip.write(encoded)
                zip.closeEntry()
                zip.putNextEntry(java.util.zip.ZipEntry("qa/nonce.txt"))
                zip.write(UUID.randomUUID().toString().toByteArray(Charsets.US_ASCII))
                zip.closeEntry()
            }
            val archiveHash = digest(file)
            var bodyFailure: Throwable? = null
            try {
                val nonce = UUID.randomUUID().toString().replace("-", "")
                val evidence = File(instrumentation.targetContext.cacheDir, "reader-jpeg-dark-$nonce")
                check(evidence.mkdir()) { "JPEG evidence directory must be fresh" }
                val authored = requireNotNull(BitmapFactory.decodeByteArray(encoded, 0, encoded.size))
                val expected = try {
                    fractions.map { authored.getPixel((authored.width * it).toInt(), authored.height / 2) }
                } finally { authored.recycle() }
                assertTrue(Color.blue(expected[0]) > 200 && Color.red(expected[1]) > 200)

                val uri = Uri.fromFile(file)
                val deadline = SystemClock.uptimeMillis() + 25_000
                var previous = -1L
                var epoch = -1L
                lateinit var root: View
                lateinit var reader: ReaderModel
                withOrdinaryPreviewModel(scenario) {
                    reader = it
                    previous = reader.documentId
                    reader.updateAppAppearance(appearance)
                    reader.open(uri)
                }
                await(deadline, "Saved JPEG did not open") {
                    var ready = false
                    withOrdinaryPreviewModel(scenario) {
                        assertSame(reader, it)
                        assertNull(reader.error)
                        val info = reader.info
                        ready = reader.documentId > previous && reader.source == uri && reader.readerVisible &&
                            !reader.loading && info != null
                    }
                    ready
                }
                scenario.onActivity { activity ->
                    OrdinaryMainActivityScope.verify(activity)
                    root = activity.window.decorView
                    epoch = reader.documentId
                    val info = requireNotNull(reader.info)
                    assertEquals("key", info.format)
                    assertEquals("EMBEDDED_PREVIEW_ONLY", info.fidelity)
                    assertEquals(1, info.pageCount)
                    assertFalse(info.textAvailable || info.supportsPointSelection)
                    reader.choosePageView(false)
                    reader.setAppearance(settings, epoch)
                }

                fun stamp(activity: MainActivity, zoom: Float): DarkJpegFrame? {
                    val preview = previewFrame(activity, file, epoch, horizontal = false) ?: return null
                    if (activity.window.decorView !== root || ViewModelProvider(activity)[ReaderModel::class.java] !== reader ||
                        reader.appAppearance != appearance || reader.appearanceForControls != settings || preview.pose.zoom != zoom) {
                        return null
                    }
                    val motion = readerRenderDemandSnapshot(reader)
                    if (!motion.has("zoomAnimationStart") || !motion.isNull("zoomAnimationStart") ||
                        motion.getJSONObject("fieldErrors").has("zoomAnimationStart")) return null
                    val views = nativeTestViews(root)
                    val pages = views.filterIsInstance<NativeReaderPages>().single { it.isShown }
                    val row = pages.layoutManager?.findViewByPosition(0) ?: return null
                    val chrome = views.filterIsInstance<NativeDocumentChrome>().singleOrNull { it.isShown } ?: return null
                    val header = readerChromeBar(chrome, Gravity.TOP)
                    val dock = readerChromeBar(chrome, Gravity.BOTTOM)
                    val at = IntArray(2).also(row::getLocationInWindow)
                    val samples = fractions.map { fraction ->
                        val mapped = preview.geometry.itemAt(fraction, .5f * preview.geometry.fullHeight)
                        val x = (at[0] + mapped.x).toInt()
                        val y = (at[1] + mapped.y).toInt()
                        Rect(x - 8, y - 8, x + 8, y + 8)
                    }
                    val capture = Rect(samples[0]).apply { union(samples[1]) }
                    if (listOf(row, pages, root).any { nativeTestBounds(it)?.contains(RectF(capture)) != true } ||
                        listOfNotNull(nativeTestBounds(header), nativeTestBounds(dock)).any {
                            RectF.intersects(it, RectF(capture))
                        }) return null
                    return DarkJpegFrame(preview, samples[0], samples[1], capture)
                }

                fun retainFrame(phase: String, frame: DarkJpegFrame, pixels: Bitmap) {
                    val png = File(evidence, "$phase.png")
                    check(png.createNewFile())
                    png.outputStream().use { check(pixels.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                    val pose = frame.preview.pose
                    val record = JSONObject().put("schema", 1).put("nonce", nonce).put("phase", phase)
                        .put("status", "captured").put("sourceSha256", hex(archiveHash))
                        .put("documentEpoch", frame.preview.epoch).put("publicationEpoch", frame.preview.publication)
                        .put("mode", settings.mode.name).put("appTheme", appearance.theme.name)
                        .put("pose", JSONObject().put("zoom", pose.zoom.toDouble())
                            .put("centerX", pose.centerX.toDouble()).put("centerY", pose.centerY.toDouble())
                            .put("rotation", pose.rotation))
                        .put("captureBoundsInWindow", frame.capture.toShortString())
                        .put("leftProbeInWindow", frame.left.toShortString()).put("rightProbeInWindow", frame.right.toShortString())
                        .put("png", JSONObject().put("path", "cache/${evidence.name}/${png.name}")
                            .put("width", pixels.width).put("height", pixels.height)
                            .put("bytes", png.length()).put("sha256", hex(digest(png))))
                    val receipt = File(evidence, "$phase.json")
                    check(receipt.createNewFile())
                    receipt.writeText(record.toString(2))
                    instrumentation.sendStatus(2, android.os.Bundle().apply {
                        putString("stream", "ALLDOC_IWORK_JPEG_DARK_FRAME $record\n")
                    })
                }

                fun checkPixels(phase: String, zoom: Float): DarkJpegFrame {
                    await(deadline, "No exposed, settled Adaptive Dark JPEG frame at zoom $zoom") {
                        var ready = false
                        scenario.onActivity { ready = stamp(it, zoom) != null }
                        ready
                    }
                    check(SystemClock.uptimeMillis() < deadline)
                    var accepted: DarkJpegFrame? = null
                    val pixels = copyOwnedCommittedWindow(scenario, root, "iWork-jpeg-dark-$zoom",
                        { frame -> accepted = frame; frame.capture },
                        minOf(deadline, SystemClock.uptimeMillis() + 3_000), OrdinaryMainActivityScope::verify,
                        captureWindow = { it.window }, stamp = { stamp(it, zoom) })
                    val frame = requireNotNull(accepted)
                    try {
                        // Preserve this accepted copy before comparing any pixels. A failed fit
                        // retains its own evidence, and a failed zoom cannot overwrite fit.
                        retainFrame(phase, frame, pixels)
                        for ((index, area) in listOf(frame.left, frame.right).withIndex()) {
                            val reference = expected[index]
                            for (y in area.top until area.bottom) for (x in area.left until area.right) {
                                val actual = pixels.getPixel(x - frame.capture.left, y - frame.capture.top)
                                val error = maxOf(kotlin.math.abs(Color.red(actual) - Color.red(reference)),
                                    kotlin.math.abs(Color.green(actual) - Color.green(reference)),
                                    kotlin.math.abs(Color.blue(actual) - Color.blue(reference)))
                                assertTrue("JPEG zoom $zoom sample $index changed decoded color: expected=$reference actual=$actual",
                                    Color.alpha(actual) == 255 && error <= 3)
                            }
                        }
                    } finally { pixels.recycle() }
                    return frame
                }

                val fit = checkPixels("fit", 1f)
                lateinit var pages: NativeReaderPages
                lateinit var token: IBinder
                var firstTap = -1L
                fun tap(activity: MainActivity, first: Boolean) {
                    OrdinaryMainActivityScope.verify(activity)
                    assertSame(root, activity.window.decorView)
                    assertTrue(root.hasWindowFocus())
                    assertEquals(epoch, reader.documentId)
                    val stillFit = requireNotNull(stamp(activity, 1f))
                    assertEquals(fit.preview.pose, stillFit.preview.pose)
                    assertEquals(fit.preview.geometry, stillFit.preview.geometry)
                    assertEquals(fit.preview.crop, stillFit.preview.crop)
                    val current = nativeTestViews(root).filterIsInstance<NativeReaderPages>().single { it.isShown }
                    if (first) {
                        pages = current
                        token = checkNotNull(pages.windowToken)
                    }
                    assertSame(pages, current)
                    assertSame(token, pages.windowToken)
                    val at = IntArray(2).also(pages::getLocationInWindow)
                    val x = fit.preview.crop.exactCenterX() - at[0]
                    val y = fit.preview.crop.exactCenterY() - at[1]
                    val down = SystemClock.uptimeMillis()
                    check(down < deadline)
                    if (first) firstTap = down
                    else check(down - firstTap < ViewConfiguration.getDoubleTapTimeout())
                    fun event(action: Int) {
                        val touch = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
                        touch.source = InputDevice.SOURCE_TOUCHSCREEN
                        try { assertTrue("Saved JPEG zoom touch $action was not accepted", pages.dispatchTouchEvent(touch)) }
                        finally { touch.recycle() }
                    }
                    try { event(MotionEvent.ACTION_DOWN); event(MotionEvent.ACTION_UP) }
                    catch (failure: Throwable) {
                        try { event(MotionEvent.ACTION_CANCEL) } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                        throw failure
                    }
                }
                scenario.onActivity { tap(it, first = true) }
                SystemClock.sleep(80)
                scenario.onActivity { tap(it, first = false) }
                val zoomed = checkPixels("zoom", 2f)
                assertTrue("2× must change the painted document geometry", zoomed.preview.geometry.scale > fit.preview.geometry.scale)
            } catch (failure: Throwable) {
                bodyFailure = failure
                throw failure
            } finally {
                // This runs inside the ordinary fixture, before the Activity or private store retires.
                try {
                    assertArrayEquals("Dark zoom must preserve the original preview archive", archiveHash, digest(file))
                } catch (hashFailure: Throwable) {
                    bodyFailure?.addSuppressed(hashFailure) ?: throw hashFailure
                }
            }
        }
    }

    @Test fun missingSavedPreviewShowsItsWarningWithoutInventingDocumentText() {
        val persistence = ReaderActivityPersistenceRule()
        val description = Description.createTestDescription(ReaderChromeTest::class.java,
            "missingSavedPreviewShowsItsWarningWithoutInventingDocumentText")
        persistence.apply(object : Statement() {
            override fun evaluate() = verifyMissingSavedPreview(persistence)
        }, description).evaluate()
    }

    private fun verifyMissingSavedPreview(persistence: ReaderActivityPersistenceRule) {
        val marker = "UndecodedIwaBody-${UUID.randomUUID()}"
        val warning = "This iWork package has no supported embedded preview. Export it as PDF or Office format."
        lateinit var file: File
        lateinit var sourceHash: ByteArray
        persistence.runOrdinaryFullscreen { scenario ->
            file = File(persistence.context.cacheDir, "reader-missing-preview-${UUID.randomUUID()}.key")
            java.util.zip.ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry("Index/Document.iwa"))
                zip.write(marker.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            sourceHash = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            val uri = Uri.fromFile(file)
            var previous = -1L
            withOrdinaryPreviewModel(scenario) { reader ->
                previous = reader.documentId
                reader.open(uri)
            }
            var epoch = -1L
            await {
                withOrdinaryPreviewModel(scenario) { reader ->
                    assertNull(reader.error)
                    val info = reader.info
                    if (reader.documentId > previous && reader.source == uri &&
                        reader.currentTitle == file.name && !reader.loading && !reader.textMode && info != null) {
                        assertEquals("iwork", info.format)
                        assertEquals("Absent preview metadata has one rendered page", 1, info.pageCount)
                        assertEquals("EMBEDDED_PREVIEW_ONLY", info.fidelity)
                        assertTrue(info.warnings.contains(warning))
                        epoch = reader.documentId
                        reader.requestPageText(0, explicit = true)
                    }
                }
                epoch >= 0
            }
            await {
                var ready = false
                scenario.onActivity { activity ->
                    OrdinaryMainActivityScope.verify(activity)
                    val reader = ViewModelProvider(activity)[ReaderModel::class.java]
                    check(reader.documentId == epoch && reader.source == uri &&
                        reader.currentTitle == file.name && reader.readerVisible && reader.error == null)
                    val text = reader.pageText[0]
                    val pages = nativeTestViews(activity.window.decorView).filterIsInstance<NativeReaderPages>()
                        .singleOrNull { it.isShown && it.isAttachedToWindow }
                    if (text != null && pages != null && !reader.loading) {
                        assertFalse("The IWA body must not be fabricated as readable text", marker in text.text)
                        assertTrue("The complete metadata page must be available", text.complete)
                        assertEquals("Only the exact legitimate saved-preview metadata is readable", "Saved previews", text.text)
                        val raw = StringWriter().also { pages.dumpPageFrame("", PrintWriter(it)) }.toString()
                        ready = raw.startsWith("alldocPageFrame=") &&
                            readerVisibleDrawsCompleted(JSONObject(raw.substringAfter('=')), epoch, listOf(0))
                    }
                }
                ready
            }
            withPreviewAccessibility { automation ->
                val windows = OrdinaryPreviewWindows(scenario, automation)
                await { windows.readerMounted() }
                await { windows.openFileInfo() }
                await { windows.warningWithoutMarker(warning, marker) }
            }
            // Metadata may legitimately be selected and copied.
        }
        assertArrayEquals("Opening and inspecting the warning must preserve the original package", sourceHash,
            MessageDigest.getInstance("SHA-256").digest(file.readBytes()))
    }

    private fun withOrdinaryPreviewModel(scenario: ActivityScenario<MainActivity>, block: (ReaderModel) -> Unit) {
        scenario.onActivity { activity ->
            OrdinaryMainActivityScope.verify(activity)
            block(ViewModelProvider(activity)[ReaderModel::class.java])
        }
    }

    private fun withPreviewAccessibility(block: (UiAutomation) -> Unit) {
        val automation = checkNotNull(instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES))
        val original = automation.serviceInfo.flags
        val scoped = original or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        var failure: Throwable? = null
        try {
            if (scoped != original) automation.serviceInfo = automation.serviceInfo.apply { flags = scoped }
            block(automation)
        } catch (caught: Throwable) {
            failure = caught
            throw caught
        } finally {
            if (scoped != original) {
                try { automation.serviceInfo = automation.serviceInfo.apply { flags = original } }
                catch (cleanup: Throwable) { failure?.addSuppressed(cleanup) ?: throw cleanup }
            }
        }
    }

    @Suppress("DEPRECATION") // Recycle node/window handles for all supported platform versions.
    private inner class OrdinaryPreviewWindows(
        private val scenario: ActivityScenario<MainActivity>,
        private val automation: UiAutomation,
    ) {
        private var chooserAwaitingRetirement: View? = null

        fun readerMounted(): Boolean = activeRoot(PreviewPane.READER) { root, _ ->
            scan(root) { node, _ -> matches(node, "Document pages") }.matched
        } ?: false

        fun openFileInfo(): Boolean = clickReaderAction("File info")

        fun openViewAndZoom(): Boolean {
            check(chooserAwaitingRetirement == null)
            return clickReaderAction("View and zoom")
        }

        private fun clickReaderAction(label: String): Boolean = activeRoot(PreviewPane.READER) { root, witness ->
            val action = scan(root) { node, ancestors ->
                if (!matches(node, label)) false
                else actionOwner(node, ancestors)?.let { owner ->
                    focusedWindow(PreviewPane.READER) == witness && owner.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                } == true
            }
            if (!action.matched) scan(root) { node, _ ->
                val reveal = node.actionList.firstOrNull { it.label == "Show reading controls" }
                reveal != null && focusedWindow(PreviewPane.READER) == witness && node.performAction(reveal.id)
            }
            action.matched
        } ?: false

        fun selectViewMode(mode: String): Boolean = activeRoot(PreviewPane.VIEW_AND_ZOOM) { root, witness ->
            check(chooserAwaitingRetirement == null)
            var normal = false
            var present = false
            var text = false
            val choices = scan(root) { node, _ ->
                normal = normal || matchesViewChoice(node, "Normal")
                present = present || matchesViewChoice(node, "Present")
                text = text || matchesViewChoice(node, "Text")
                false
            }
            if (!choices.complete || !normal || !present || focusedWindow(PreviewPane.VIEW_AND_ZOOM) != witness) false
            else {
                assertFalse("A saved JPEG must not expose a Text view", text)
                val accepted = scan(root) { node, ancestors ->
                    if (!matchesViewChoice(node, mode)) false
                    else actionOwner(node, ancestors)?.let { owner ->
                        focusedWindow(PreviewPane.VIEW_AND_ZOOM) == witness &&
                            owner.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    } == true
                }.matched
                if (accepted) chooserAwaitingRetirement = witness.root
                accepted
            }
        } ?: false

        private fun matchesViewChoice(node: AccessibilityNodeInfo, name: String): Boolean =
            matches(node, name) || matches(node, "$name view")

        @android.annotation.TargetApi(29)
        fun readerWithoutViewChooser(): Boolean {
            val previous = checkNotNull(chooserAwaitingRetirement)
            val retired = activeRoot(PreviewPane.READER) { _, witness ->
                var chooserRetired = false
                scenario.onActivity { activity ->
                    OrdinaryMainActivityScope.verify(activity)
                    chooserRetired = !previous.isAttachedToWindow && WindowInspector.getGlobalWindowViews().none {
                        it === previous || isOwnedViewChooser(activity, it)
                    }
                }
                chooserRetired && focusedWindow(PreviewPane.READER) == witness
            } ?: false
            if (retired) chooserAwaitingRetirement = null
            return retired
        }

        fun hasSelectablePreviewMetadata(): Boolean = activeRoot(PreviewPane.FILE_INFO) { root, witness ->
            var preview = false
            var selectableKind = false
            val scan = scan(root) { node, _ ->
                if (matches(node, "Embedded preview")) preview = true
                if (visible(node) && node.text?.toString() == "KEY" &&
                    node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_SELECTION }) {
                    selectableKind = true
                }
                false
            }
            scan.complete && preview && selectableKind && focusedWindow(PreviewPane.FILE_INFO) == witness
        } ?: false

        fun warningWithoutMarker(warning: String, marker: String): Boolean =
            activeRoot(PreviewPane.FILE_INFO) { root, witness ->
                var warningVisible = false
                var markerVisible = false
                val scan = scan(root) { node, _ ->
                    if (matches(node, warning)) warningVisible = true
                    if (node.text?.contains(marker) == true || node.contentDescription?.contains(marker) == true)
                        markerVisible = true
                    false // Search the whole visible dialog even after finding the warning.
                }
                if (!scan.complete || focusedWindow(PreviewPane.FILE_INFO) != witness) false
                else {
                    assertFalse("The undecoded body must not leak into the visible information panel", markerVisible)
                    warningVisible
                }
            } ?: false

        @android.annotation.TargetApi(30) // The ordinary scope rejects earlier versions before launch.
        private fun <T> activeRoot(pane: PreviewPane, block: (AccessibilityNodeInfo, PreviewWindow) -> T): T? {
            val witness = focusedWindow(pane) ?: return null
            val root = automation.rootInActiveWindow ?: return null
            try {
                if (root.windowId != witness.id ||
                    root.packageName?.toString() != instrumentation.targetContext.packageName) return null
                val window = root.window ?: return null
                try {
                    if (window.id != witness.id || window.displayId != Display.DEFAULT_DISPLAY ||
                        window.type != AccessibilityWindowInfo.TYPE_APPLICATION ||
                        !window.isActive || !window.isFocused || focusedWindow(pane) != witness) return null
                    return block(root, witness)
                } finally { window.recycle() }
            } finally { root.recycle() }
        }

        @android.annotation.TargetApi(29)
        private fun focusedWindow(pane: PreviewPane): PreviewWindow? {
            var witness: PreviewWindow? = null
            scenario.onActivity { activity ->
                OrdinaryMainActivityScope.verify(activity)
                val decor = activity.window.decorView
                val target = if (pane == PreviewPane.READER) decor.takeIf(::focusedOnDefaultDisplay) else
                    WindowInspector.getGlobalWindowViews().singleOrNull { candidate ->
                        candidate !== decor && focusedOnDefaultDisplay(candidate) && when (pane) {
                            PreviewPane.FILE_INFO -> nativeTestViews(candidate).any { content ->
                                // NativeReaderPanels passes this Activity directly to its File info NativeSurface.
                                content is NativeSurface && content.context === activity && content.isAttachedToWindow &&
                                    content.isShown && content.rootView === candidate &&
                                    content.windowToken == candidate.windowToken && content.accessibilityPaneTitle == "File info"
                            }
                            PreviewPane.VIEW_AND_ZOOM -> isOwnedViewChooser(activity, candidate)
                            PreviewPane.READER -> false
                        }
                    }
                if (target == null) return@onActivity
                val token = target.windowToken ?: return@onActivity
                val node = target.createAccessibilityNodeInfo()
                try {
                    if (node.windowId >= 0) witness = PreviewWindow(target, token, node.windowId)
                } finally { node.recycle() }
            }
            return witness
        }

        private fun isOwnedViewChooser(activity: MainActivity, decor: View): Boolean {
            val sheet = decor.findViewTreeOnBackPressedDispatcherOwner() as? NativeActionSheet ?: return false
            val content = sheet.contentView
            if (!sheet.isShowing || sheet.window?.decorView !== decor || !content.isAttachedToWindow ||
                !content.isShown || content.rootView !== decor || content.windowToken != decor.windowToken ||
                content.accessibilityPaneTitle?.toString() != "View and zoom") return false
            var context = sheet.context
            repeat(16) {
                if (context === activity) return true
                context = (context as? ContextWrapper)?.baseContext ?: return false
            }
            return false
        }

        private fun focusedOnDefaultDisplay(view: View): Boolean =
            view.isAttachedToWindow && view.isShown && view.hasWindowFocus() &&
                view.display?.displayId == Display.DEFAULT_DISPLAY

        private fun scan(root: AccessibilityNodeInfo,
            match: (AccessibilityNodeInfo, List<AccessibilityNodeInfo>) -> Boolean,
        ): PreviewTreeScan {
            var complete = root.isVisibleToUser
            var visited = 0
            fun walk(node: AccessibilityNodeInfo, ancestors: List<AccessibilityNodeInfo>): Boolean {
                check(++visited <= 4096 && ancestors.size <= 24) { "Preview accessibility tree exceeded its bound" }
                if (node.isVisibleToUser && match(node, ancestors)) return true
                val children = node.childCount
                check(children <= 96) { "Preview accessibility node exceeded its child bound" }
                for (index in 0 until children) {
                    val child = node.getChild(index)
                    if (child == null) {
                        complete = false
                        continue
                    }
                    try {
                        if (walk(child, ancestors + node)) return true
                    } finally { child.recycle() }
                }
                return false
            }
            val matched = walk(root, emptyList())
            return PreviewTreeScan(matched, complete && !matched)
        }
    }

    private enum class PreviewPane { READER, FILE_INFO, VIEW_AND_ZOOM }

    private data class PreviewWindow(val root: View, val token: IBinder, val id: Int)
    private data class PreviewTreeScan(val matched: Boolean, val complete: Boolean)

    private data class PreviewFrame(val bitmap: Bitmap, val generation: Int, val epoch: Long,
        val horizontal: Boolean, val pose: ViewportState, val geometry: NativePageGeometry,
        val publication: Long, val detail: ReaderPageDetail?, val detailGeneration: Int?, val crop: Rect)

    private fun previewDetailMatches(detail: ReaderPageDetail?, published: JSONObject?, drawn: JSONObject?): Boolean {
        if (detail == null) return published == null && drawn == null
        val bitmap = detail.bitmap
        if (bitmap.isRecycled || published == null || drawn == null) return false
        val region = detail.region
        val coordinates = listOf("left" to region.left, "top" to region.top,
            "right" to region.right, "bottom" to region.bottom)
        return published.getJSONObject("region").let {
            it.getInt("outputWidth") == region.width && it.getInt("outputHeight") == region.height
        } && drawn.getInt("regionOutputWidth") == region.width &&
            drawn.getInt("regionOutputHeight") == region.height && listOf(published, drawn).all { record ->
                val pixels = record.getJSONObject("bitmap")
                val area = record.getJSONObject("region")
                record.getInt("wrapperTag") == System.identityHashCode(detail) &&
                    !pixels.getBoolean("recycled") &&
                    pixels.getInt("identityTag") == System.identityHashCode(bitmap) &&
                    pixels.getInt("generationId") == bitmap.generationId &&
                    pixels.getInt("width") == bitmap.width && pixels.getInt("height") == bitmap.height &&
                    coordinates.all { (key, value) -> area.getJSONObject(key).getInt("rawBits") == value.toRawBits() }
            }
    }

    /** Join the completed base and any detail draw to a small actual window sample. */
    private fun previewFrame(activity: MainActivity, file: File, epoch: Long, horizontal: Boolean,
        onRejected: ((String) -> Unit)? = null,
    ): PreviewFrame? {
        fun reject(reason: String): PreviewFrame? {
            onRejected?.invoke(reason)
            return null
        }
        OrdinaryMainActivityScope.verify(activity)
        val decor = activity.window.decorView
        if (!decor.isAttachedToWindow || !decor.isShown || !decor.hasWindowFocus())
            return reject("reader window detached, hidden or unfocused")
        val reader = ViewModelProvider(activity)[ReaderModel::class.java]
        if (reader.documentId != epoch || reader.currentTitle != file.name || reader.source != Uri.fromFile(file) ||
            reader.loading || reader.error != null || reader.textMode || reader.horizontalPages != horizontal ||
            reader.info?.textAvailable != false || reader.viewport.rotation != 0)
            return reject("document identity, readiness or mode changed")
        val pages = nativeTestViews(decor).filterIsInstance<NativeReaderPages>()
            .singleOrNull { it.isShown && it.isAttachedToWindow } ?: return reject("no unique mounted pages view")
        val child = pages.layoutManager?.findViewByPosition(0) ?: return reject("preview row not placed")
        val image = reader.pageImages[0] ?: return reject("preview base missing")
        val geometry = pages.pageGeometry(0) ?: return reject("preview geometry missing")
        if (pages.isLayoutRequested || child.isLayoutRequested || pages.hasPendingAdapterUpdates() ||
            pages.scrollState != androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE)
            return reject("preview layout, adapter or scroll not settled")
        if (image.bitmap.isRecycled || pages.displayedPageBitmap(0) !== image.bitmap ||
            pages.displayedPagePose(0) != reader.viewport) return reject("displayed base or pose differs from model")
        val raw = StringWriter().also { pages.dumpPageFrame("", PrintWriter(it)) }.toString()
        if (!raw.startsWith("alldocPageFrame=")) return reject("preview draw diagnostic missing")
        val frame = JSONObject(raw.substringAfter('='))
        val detail = reader.pageDetails[0]
        if (!readerVisibleDrawsCompleted(frame, epoch, listOf(0)))
            return reject("no current completed preview draw (model detail=${detail != null})")
        val rows = frame.getJSONArray("pages")
        val row = (0 until rows.length()).map(rows::getJSONObject).single { it.getInt("page") == 0 }
        val draw = row.getJSONObject("draw").getJSONObject("lastCompletedImageDraw")
        val base = draw.getJSONObject("base")
        val bitmap = base.getJSONObject("bitmap")
        val placed = draw.getJSONObject("geometry")
        if (base.getInt("wrapperTag") != System.identityHashCode(image) ||
            bitmap.getInt("identityTag") != System.identityHashCode(image.bitmap) ||
            bitmap.getInt("generationId") != image.bitmap.generationId ||
            placed.getInt("rotation") != geometry.rotation || listOf(
                "sourceLeft" to geometry.source.left, "sourceTop" to geometry.source.top,
                "sourceRight" to geometry.source.right, "sourceBottom" to geometry.source.bottom,
                "centerX" to geometry.centerX, "centerY" to geometry.centerY,
                "scale" to geometry.scale, "fullHeight" to geometry.fullHeight,
            ).any { (key, value) -> placed.getJSONObject(key).getInt("rawBits") != value.toRawBits() })
            return reject("completed base or geometry differs from model")
        val drawnDetail = draw.optJSONObject("detail")
        val publishedDetail = row.optJSONObject("publishedDetail")
        if (!previewDetailMatches(detail, publishedDetail, drawnDetail)) {
            return reject("detail disagrees (model=${detail != null}, published=${publishedDetail != null}, drawn=${drawnDetail != null})")
        }
        val at = IntArray(2).also(child::getLocationInWindow)
        val center = geometry.itemAt(.5f, .5f * geometry.fullHeight)
        val x = (at[0] + center.x).toInt(); val y = (at[1] + center.y).toInt()
        val crop = Rect(x - 8, y - 8, x + 8, y + 8)
        // Keep every sampled pixel inside the authored image and the currently visible page.
        val imageTop = geometry.itemAt(.25f, .25f * geometry.fullHeight)
        val imageBottom = geometry.itemAt(.75f, .75f * geometry.fullHeight)
        val interior = RectF(at[0] + imageTop.x, at[1] + imageTop.y,
            at[0] + imageBottom.x, at[1] + imageBottom.y)
        if (!interior.contains(RectF(crop)) || nativeTestBounds(child)?.contains(RectF(crop)) != true ||
            nativeTestBounds(pages)?.contains(RectF(crop)) != true ||
            nativeTestBounds(decor)?.contains(RectF(crop)) != true) return reject("sample no longer within visible JPEG")
        return PreviewFrame(image.bitmap, image.bitmap.generationId, epoch, horizontal, reader.viewport,
            geometry.copy(source = RectF(geometry.source)), frame.getLong("publicationEpoch"),
            detail, detail?.bitmap?.generationId, crop)
    }

    private fun verifyJpegPreview(scenario: ActivityScenario<MainActivity>, file: File, epoch: Long,
        deadline: Long, horizontal: Boolean, longPress: Boolean) {
        lateinit var root: View
        await(deadline, "The JPEG preview did not reach a completed draw") {
            var ready = false
            scenario.onActivity { activity ->
                root = activity.window.decorView
                ready = previewFrame(activity, file, epoch, horizontal) != null
            }
            ready
        }
        val captureDeadline = minOf(deadline, SystemClock.uptimeMillis() + 3_000)
        check(captureDeadline > SystemClock.uptimeMillis()) { "No case budget remains for JPEG capture" }
        val capture = copyOwnedCommittedWindow(scenario, root, "jpeg-preview-$horizontal", { it.crop },
            captureDeadline, OrdinaryMainActivityScope::verify, captureWindow = { it.window },
            stamp = { previewFrame(it, file, epoch, horizontal) })
        try {
            assertEquals(16, capture.width)
            assertEquals(16, capture.height)
            for (y in 0 until capture.height) for (x in 0 until capture.width) {
                val color = capture.getPixel(x, y)
                assertTrue("Authored blue JPEG pixel ($x,$y) was ${Integer.toHexString(color)}",
                    Color.alpha(color) == 255 && Color.blue(color) >= 223 &&
                        Color.red(color) <= 32 && Color.green(color) <= 32)
            }
        } finally { capture.recycle() }
        if (!longPress) return
        val hold = ViewConfiguration.getLongPressTimeout().toLong() + 100
        check(hold + 1_000 < deadline - SystemClock.uptimeMillis()) { "Long press exceeds remaining case budget" }
        lateinit var pages: NativeReaderPages
        lateinit var token: IBinder
        var down = 0L; var x = 0f; var y = 0f
        fun dispatch(activity: MainActivity, action: Int) {
            OrdinaryMainActivityScope.verify(activity)
            check(activity.window.decorView === root && pages.rootView === root &&
                pages.windowToken === token && pages.isAttachedToWindow)
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { assertTrue("Preview must receive touch $action", pages.dispatchTouchEvent(event)) }
            finally { event.recycle() }
        }
        fun noDocumentSelection(activity: MainActivity, phase: String) {
            val mode = if (horizontal) "Present" else "Normal"
            val frame = previewFrame(activity, file, epoch, horizontal) { reason ->
                fail("The same preview must still be drawn ($mode, $phase). $reason")
            }
            assertNotNull("The same preview must still be drawn ($mode, $phase)", frame)
            assertSame("The long press must still own the current page view", pages,
                nativeTestViews(activity.window.decorView).filterIsInstance<NativeReaderPages>()
                    .singleOrNull { it.isShown && it.isAttachedToWindow })
            assertFalse("A JPEG preview has no selectable document text", pages.hasActiveSelection(epoch))
            listOf("Copy selected text", "Clear text selection", "Select all text").forEach {
                assertNull(it, nativeTestAction(pages, it))
            }
            assertNull("No document-selection Copy toolbar", nativeTestTextAction(activity.window.decorView, "Copy"))
        }
        var pressed = false
        var primary: Throwable? = null
        try {
            scenario.onActivity { activity ->
                val frame = requireNotNull(previewFrame(activity, file, epoch, horizontal))
                pages = nativeTestViews(root).filterIsInstance<NativeReaderPages>().single { it.isShown }
                token = checkNotNull(pages.windowToken)
                val at = IntArray(2).also(pages::getLocationInWindow)
                x = frame.crop.exactCenterX() - at[0]; y = frame.crop.exactCenterY() - at[1]
                down = SystemClock.uptimeMillis(); pressed = true
                dispatch(activity, MotionEvent.ACTION_DOWN)
            }
            SystemClock.sleep(hold)
            scenario.onActivity { activity ->
                noDocumentSelection(activity, "held")
                dispatch(activity, MotionEvent.ACTION_UP)
                pressed = false
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity { noDocumentSelection(it, "released") }
        } catch (failure: Throwable) { primary = failure; throw failure }
        finally {
            if (pressed) try { scenario.onActivity { dispatch(it, MotionEvent.ACTION_CANCEL) } }
            catch (cleanup: Throwable) { if (primary != null) primary.addSuppressed(cleanup) else throw cleanup }
        }
    }

    private fun open(scenario: ActivityScenario<MainActivity>, file: File, text: Boolean = false) {
        var previous = 0L
        scenario.onActivity { it.verifyTestDisplay(); val model = ViewModelProvider(it)[ReaderModel::class.java]
            previous = model.documentId; model.open(Uri.fromFile(file)) }
        await { model(scenario) {
            assertNull(it.error)
            it.documentId > previous && it.currentTitle == file.name && it.info != null && !it.loading &&
                it.textMode == text && (!text || !it.textLoading)
        } }
        revealControls(scenario)
        await { bounds(scenario, if (text) "Home" else "Document pages") != null }
    }

    private fun model(scenario: ActivityScenario<MainActivity>, block: (ReaderModel) -> Boolean): Boolean {
        var result = false
        scenario.onActivity { it.verifyTestDisplay(); result = block(ViewModelProvider(it)[ReaderModel::class.java]) }
        return result
    }

    private fun withReader(file: File,
        block: (ActivityScenario<MainActivity>, OwnedWindowFrameMetrics, markOwnedHome: () -> Unit) -> Unit,
    ) {
        val preferences = instrumentation.targetContext.getSharedPreferences("reader", 0)
        val hadResume = preferences.contains("activeDocument")
        val previousResume = preferences.getString("activeDocument", null)
        val fixtureHash = file.inputStream().use { input ->
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }
        check(fixtureHash != previousResume) { "Fixture must not own the previous resume target" }
        val deadline = requireNotNull(InstrumentationRegistry.getArguments().getString("alldocDeadlineElapsedMs")).toLong()
        var primary: Throwable? = null
        var scenarioClosed = false
        var ownedHomeClear = false
        try {
            val scenario = launchOwnedMainReaderActivity()
            AutoCloseable { scenario.close(); scenarioClosed = true }.use {
                lateinit var frames: OwnedWindowFrameMetrics
                scenario.onActivity { activity ->
                    frames = OwnedWindowFrameMetrics.attach(activity) { activity.verifyTestDisplay() }
                }
                var interactionFailure: Throwable? = null
                try { block(scenario, frames) {
                    // Home intentionally clears resume. Bind that possible cleanup state
                    // to this fixture before dispatch, without accepting another target.
                    check(!ownedHomeClear) { "Fixture Home was already marked" }
                    check(model(scenario) { it.readerVisible && it.textMode })
                    val remaining = deadline - SystemClock.elapsedRealtime()
                    check(remaining > 0) { "No time remains for fixture Home" }
                    runBlocking {
                        withTimeout(remaining) {
                            ReaderModel.orderedStateRead {
                                check(preferences.getString("activeDocument", null) == fixtureHash) {
                                    "Fixture does not own the current resume target"
                                }
                                ownedHomeClear = true
                            }
                        }
                    }
                } }
                catch (failure: Throwable) { interactionFailure = failure; throw failure }
                finally {
                    try { finishFrames(scenario, frames) }
                    catch (cleanup: Throwable) {
                        if (interactionFailure != null) interactionFailure.addSuppressed(cleanup) else throw cleanup
                    }
                }
            }
        } catch (failure: Throwable) { primary = failure; throw failure }
        finally {
            try {
                check(scenarioClosed) { "Activity teardown was not confirmed; resume target preserved" }
                val remaining = deadline - SystemClock.elapsedRealtime()
                check(remaining > 0) { "No time remains to restore the fixture resume target" }
                runBlocking {
                    withTimeout(remaining) {
                        // Scenario.close has destroyed the model. Drain its ordered writes first.
                        ReaderModel.orderedStateRead {
                            val current = preferences.getString("activeDocument", null)
                            if (preferences.contains("activeDocument") != hadResume || current != previousResume) {
                                val ownedClear = ownedHomeClear && current == null && !preferences.contains("activeDocument")
                                check(current == fixtureHash || ownedClear) { "Resume target changed outside this fixture; preserved" }
                                val editor = preferences.edit()
                                if (hadResume) editor.putString("activeDocument", previousResume) else editor.remove("activeDocument")
                                check(editor.commit()) { "Could not restore the previous resume target" }
                            }
                            check(preferences.contains("activeDocument") == hadResume &&
                                preferences.getString("activeDocument", null) == previousResume)
                        }
                    }
                }
                OwnedReaderObserver.emit("fixture-resume-restored", mapOf("fixtureHash" to fixtureHash,
                    "previousTargetPresent" to hadResume))
            } catch (cleanup: Throwable) {
                if (primary != null) primary.addSuppressed(cleanup) else throw cleanup
            }
        }
    }

    private fun phase(scenario: ActivityScenario<MainActivity>, frames: OwnedWindowFrameMetrics, name: String) {
        scenario.onActivity { it.verifyTestDisplay(); frames.mark(name) }
    }

    private fun finishFrames(scenario: ActivityScenario<MainActivity>, frames: OwnedWindowFrameMetrics) {
        var failure: Throwable? = null
        try { scenario.onActivity { frames.detach() } }
        catch (cleanup: Throwable) { failure = cleanup }
        try { OwnedReaderObserver.emit("window-frame-metrics", mapOf("metrics" to frames.awaitReport())) }
        catch (cleanup: Throwable) { if (failure != null) failure.addSuppressed(cleanup) else failure = cleanup }
        failure?.let { throw it }
    }

    private fun click(scenario: ActivityScenario<MainActivity>, label: String) = await {
        if (visit(scenario) { node, ancestors -> matches(node, label) &&
            actionOwner(node, ancestors)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true }) true
        else { revealControls(scenario); false }
    }

    private fun revealControls(scenario: ActivityScenario<MainActivity>) = visit(scenario) { node, _ ->
        node.actionList.firstOrNull { it.label == "Show reading controls" }?.let { node.performAction(it.id) } == true
    }

    private fun bounds(scenario: ActivityScenario<MainActivity>, label: String): Rect? {
        var result: Rect? = null
        visit(scenario) { node, _ -> if (matches(node, label)) { result = bounds(node); true } else false }
        return result
    }
    private fun actionBounds(scenario: ActivityScenario<MainActivity>, label: String): Rect? {
        var result: Rect? = null
        visit(scenario) { node, ancestors ->
            if (matches(node, label)) result = actionOwner(node, ancestors)?.let(::bounds)
            result != null
        }
        return result
    }
    private fun actionOwner(node: AccessibilityNodeInfo, ancestors: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? =
        (listOf(node) + ancestors.asReversed()).take(12)
            .takeWhile { it.isEnabled && visible(it) }.firstOrNull { it.isClickable }
    private fun bounds(node: AccessibilityNodeInfo) = Rect().also(node::getBoundsInScreen)
    private fun visible(node: AccessibilityNodeInfo) = node.isVisibleToUser && bounds(node).let { it.width() > 0 && it.height() > 0 }
    private fun matches(node: AccessibilityNodeInfo, label: String) = visible(node) &&
        (node.text?.toString() == label || node.contentDescription?.toString() == label ||
            (label == "File info" && node.text != null && node.className == "android.widget.Button" &&
                node.contentDescription?.toString() == "${node.text}, File info"))

    private fun await(deadline: Long = SystemClock.uptimeMillis() + 15_000,
        failureMessage: String = "Reader chrome did not reach the expected state", check: () -> Boolean,
    ) {
        while (SystemClock.uptimeMillis() < deadline) {
            instrumentation.waitForIdleSync()
            if (check()) return
            SystemClock.sleep(25)
        }
        fail(failureMessage)
    }

    private fun visit(scenario: ActivityScenario<MainActivity>, test: (AccessibilityNodeInfo, List<AccessibilityNodeInfo>) -> Boolean): Boolean {
        var displayId = -1
        scenario.onActivity {
            it.verifyTestDisplay()
            displayId = if (android.os.Build.VERSION.SDK_INT >= 30) it.display?.displayId ?: -1
                else it.windowManager.defaultDisplay.displayId
        }
        val root = instrumentation.uiAutomation.rootInActiveWindow ?: return false
        if (root.packageName?.toString() != instrumentation.targetContext.packageName ||
            (android.os.Build.VERSION.SDK_INT >= 30 && root.window?.displayId != displayId)) return false
        var visited = 0
        fun walk(node: AccessibilityNodeInfo, ancestors: List<AccessibilityNodeInfo>): Boolean {
            check(++visited <= 4096) { "Owned accessibility traversal exceeded its bound" }
            if (ancestors.size > 24 || !node.isVisibleToUser) return false
            if (test(node, ancestors)) return true
            return (0 until node.childCount.coerceAtMost(96)).any { index ->
                node.getChild(index)?.let { walk(it, ancestors + node) } == true
            }
        }
        return walk(root, emptyList())
    }
}
