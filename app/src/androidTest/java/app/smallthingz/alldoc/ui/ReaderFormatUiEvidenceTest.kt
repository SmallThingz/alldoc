package app.smallthingz.alldoc.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.PixelCopy
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.PageTextScope
import app.smallthingz.alldoc.core.DocumentFormats
import app.smallthingz.alldoc.core.DocumentProbe
import app.smallthingz.alldoc.sources.ExampleDocuments
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppAppearanceStore
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.PaperTexture
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import smallthingz.ui.components.NativeMaterialButtonView
import smallthingz.ui.components.NativeSurface
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** One real reader UI, one bundled document, one app theme, one controller-owned fair turn. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 26)
class ReaderFormatUiEvidenceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test(timeout = 60_000)
    fun bundledOdtPaperSwitchChangesPageGrainAndPreservesHeaderAndDockGrain() {
        val example = ExampleDocuments.list(instrumentation.targetContext).single { it.name == "office-guide.odt" }
        assertEquals("4f8182e98a4fbf49b87fc9b8db1026bb2bd901bd8a309634ffaffb3dde5c617c", example.sha256)
        val appearance = AppAppearance(AppTheme.DARK, paper = false, tint = false)
        val off = ThemeSettings(ReadingMode.ADAPTIVE_LIGHT, paperRoughness = 100, paper = false, tint = false)
        ReaderPersistenceTest().Fixture().use { fixture ->
            AppAppearanceStore(fixture.context).writeAppearance(appearance)
            fixture.launch(width = 0)
            fixture.act { it.openExample(example) }
            fixture.await { !it.loading && it.readerVisible && it.documentHash == example.sha256 }
            val reader = fixture.reader
            fixture.act { it.setTextMode(false) }
            launchReaderTestActivity().use { scenario ->
                var route: NativeReaderDocumentRoute? = null
                var collector: Job? = null
                try {
                    scenario.onActivity { activity ->
                        val mounted = NativeReaderDocumentRoute(activity, reader, {}, {}, {})
                        route = mounted
                        activity.setContentView(mounted.view)
                        collector = activity.lifecycleScope.launch { reader.changes.collect { mounted.bind(true) } }
                        mounted.bind(true)
                    }
                    val mounted = requireNotNull(route)
                    var epoch = 0L
                    scenario.onActivity { epoch = reader.documentId }
                    var retained: PaperChrome? = null
                    val priorChrome = mutableListOf<List<List<Int>>>()
                    for (settings in listOf(off, off.copy(paper = true), off)) {
                        scenario.onActivity { reader.setAppearance(settings, epoch) }
                        fun currentFrame(): PaperWindow? {
                            assertNull(reader.error)
                            assertEquals(epoch, reader.documentId)
                            if (reader.effectiveSettings != settings || reader.appAppearance != appearance || reader.pageLoading) return null
                            val bitmap = reader.pageImages[0]?.bitmap ?: return null
                            if (reader.bitmap !== bitmap) return null
                            return paperWindow(mounted, appearance, bitmap, retained)
                        }
                        var ready: PaperWindow? = null
                        val observations = JSONObject()
                        await(scenario, SystemClock.uptimeMillis() + 8_000,
                            "Paper=${settings.paper}: no focused, drawn ODT frame with exposed samples and settled header and dock", {}) {
                            ready = currentFrame()
                            ready != null && completedVisiblePages(mounted.view, epoch, observations) != null
                        }
                        val frame = requireNotNull(ready)
                        if (retained == null) retained = frame.chrome
                        else assertEquals("Chrome owners or surface-local samples changed", retained, frame.chrome)
                        val base = DocumentColors.palette(settings).background
                        val shades = (0 until 64 * 64).mapTo(mutableSetOf()) {
                            PaperTexture.pixel(base, it % 64, it / 64, settings.paperRoughness, base)
                        }
                        val until = SystemClock.uptimeMillis() + 5_000
                        while (true) {
                            val image = capture(scenario, mounted.view) {
                                assertEquals("Paper frame changed during PixelCopy", frame, currentFrame())
                            }
                            val samples = try {
                                frame.regions.map { rect ->
                                    val w = rect.width()
                                    IntArray(w * rect.height()).also { image.getPixels(it, 0, w,
                                        rect.left - frame.root.left, rect.top - frame.root.top, w, rect.height()) }.toList()
                                }
                            } finally { image.recycle() }
                            val page = samples.first().toSet()
                            val paperReady = if (settings.paper) {
                                page.all { pixel -> shades.any { shade -> inOpaqueRange(pixel, shade, shade) } } &&
                                    meaningfulPaperShades(page) >= 4 &&
                                    page.any { intensity(it) < intensity(base) - 1 } &&
                                    page.any { intensity(it) > intensity(base) + 1 }
                            } else page.all { inOpaqueRange(it, base, base) }
                            val chrome = samples.drop(1)
                            val chromeReady = chrome.zip(frame.ranges).all { (pixels, range) ->
                                val levels = pixels.map(::intensity).toSet()
                                levels.size >= 4 && levels.max() - levels.min() >= 4 &&
                                    pixels.all { inOpaqueRange(it, (range ushr 32).toInt(), range.toInt()) }
                            }
                            if (paperReady && (priorChrome.isNotEmpty() || chromeReady)) {
                                assertTrue("Header and dock must both show grain", chromeReady)
                                for (previous in priorChrome) {
                                    assertTrue("Header grain changed", sameGrainPixels(previous[0], chrome[0]))
                                    assertTrue("Dock grain changed", sameGrainPixels(previous[1], chrome[1]))
                                }
                                priorChrome.add(chrome)
                                break
                            }
                            assertTrue("Paper=${settings.paper}, base=$base, page shades=$page, chromeReady=$chromeReady",
                                SystemClock.uptimeMillis() < until)
                        }
                    }
                } finally {
                    scenario.onActivity { collector?.cancel(); route?.dispose() }
                }
            }
        }
    }

    // PixelCopy may filter or composite with one sRGB code of rounding per channel.
    private fun inOpaqueRange(pixel: Int, low: Int, high: Int): Boolean =
        pixel ushr 24 == 255 && (0..16 step 8).all { shift ->
            val value = pixel ushr shift and 255
            value >= (low ushr shift and 255) - 1 && value <= (high ushr shift and 255) + 1
        }

    private fun sameGrainPixels(previous: List<Int>, current: List<Int>): Boolean =
        previous.size == current.size && previous.indices.all { i ->
            val reference = previous[i]
            reference ushr 24 == 255 && inOpaqueRange(current[i], reference, reference)
        }

    private fun intensity(pixel: Int): Int =
        ((pixel ushr 16 and 255) + (pixel ushr 8 and 255) + (pixel and 255) + 1) / 3

    // Count separated gray levels so rounding variants of a single shade cannot supply the witness.
    private fun meaningfulPaperShades(pixels: Set<Int>): Int {
        var previous = -3
        var count = 0
        for (level in pixels.map(::intensity).toSortedSet()) {
            if (level - previous >= 3) {
                previous = level
                count++
            }
        }
        return count
    }

    private data class PaperChrome(val owners: List<View>, val headerLocal: Rect, val dockLocal: Rect)

    private data class PaperWindow(val pages: NativeReaderPages, val page: View, val bitmap: Bitmap,
        val chrome: PaperChrome, val root: Rect, val bounds: List<Rect>, val geometry: NativePageGeometry,
        val regions: List<Rect>, val ranges: List<Long>)

    private fun paperWindow(route: NativeReaderDocumentRoute, appearance: AppAppearance, bitmap: Bitmap,
        retained: PaperChrome?): PaperWindow? {
        val root = route.view
        if (!root.hasWindowFocus()) return null
        val rootClip = clippedBounds(root) ?: return null
        val views = all(root)
        val pages = views.filterIsInstance<NativeReaderPages>().singleOrNull { it.isShown } ?: return null
        if (pages.displayedPageBitmap(0) !== bitmap) return null
        val page = pages.layoutManager?.findViewByPosition(0) ?: return null
        val geometry = pages.pageGeometry(0) ?: return null
        check(geometry.rotation == 0)
        val pageBounds = bounds(page)
        val chrome = views.filterIsInstance<NativeDocumentChrome>().singleOrNull { it.isShown } ?: return null
        val header = readerChromeBar(chrome, Gravity.TOP) as NativeSurface
        val dock = readerChromeBar(chrome, Gravity.BOTTOM) as NativeSurface
        val palette = NativeReaderTheme.palette(root.context, appearance)
        if (header.paintedFillColor != palette.surface || dock.paintedFillColor != palette.raised) return null
        val home = all(header).filterIsInstance<NativeMaterialButtonView>().single { it.contentDescription == "Home" }
        val export = all(dock).filterIsInstance<NativeMaterialButtonView>().single { it.contentDescription == "Export" }
        // TextSession clips authored content at x=32 on its 640-wide page. Stay inside that paper margin.
        val a = geometry.itemAt(10f / 640, geometry.fullHeight * .15f)
        val b = geometry.itemAt(25f / 640, geometry.fullHeight * .75f)
        val blank = Rect(pageBounds.left + kotlin.math.ceil(a.x).toInt(), pageBounds.top + kotlin.math.ceil(a.y).toInt(),
            pageBounds.left + b.x.toInt(), pageBounds.top + b.y.toInt())
        if (!blank.intersect(clippedBounds(page) ?: return null) ||
            !blank.intersect(clippedBounds(pages) ?: return null) || !blank.intersect(rootClip)) return null
        blank.top = maxOf(blank.top, bounds(header).bottom)
        blank.bottom = minOf(blank.bottom, bounds(dock).top)
        if (blank.width() < 3 || blank.height() < 24) return null
        val paper = Rect(blank.left, blank.centerY() - 12, blank.right, blank.centerY() + 12)
        // Only the first frame chooses a position beneath each transparent 48dp action.
        // Later frames project the original surface texels into the window and check exposure again.
        fun underButton(button: View, surface: View, anchor: Rect?): Rect? {
            val box = bounds(button)
            val fill = bounds(surface)
            val dp = button.context::readerDp
            if (box.height() < dp(48)) return null
            val sample = if (anchor == null) {
                Rect(box.centerX() - dp(8), box.top + dp(5), box.centerX() + dp(8), box.top + dp(9))
            } else Rect(anchor).apply { offset(fill.left, fill.top) }
            // The 24dp centered icon starts at least 12dp below the top. Avoid the dock's 16dp corners.
            val aboveIcon = Rect(box.centerX() - dp(14), box.top + dp(4), box.centerX() + dp(14), box.top + dp(10))
            val rimFree = Rect(fill).apply { inset(dp(16), 0) }
            return sample.takeIf { !it.isEmpty && aboveIcon.contains(it) && rimFree.contains(it) &&
                clippedBounds(button)?.contains(it) == true && clippedBounds(surface)?.contains(it) == true &&
                rootClip.contains(it) }
        }
        val homeSample = underButton(home, header, retained?.headerLocal) ?: return null
        val exportSample = underButton(export, dock, retained?.dockLocal) ?: return null
        fun local(sample: Rect, surface: View) = Rect(sample).apply {
            val fill = bounds(surface)
            offset(-fill.left, -fill.top)
        }
        val owners = listOf(chrome, header, home, dock, export)
        val controls = PaperChrome(owners, local(homeSample, header), local(exportSample, dock))
        return PaperWindow(pages, page, bitmap, controls, bounds(root), listOf(bounds(pages), pageBounds) + owners.map(::bounds),
            geometry, listOf(paper, homeSample, exportSample), listOf(header.paintedTextSurface, dock.paintedTextSurface))
    }

    @Test(timeout = 110_000)
    fun selectedBundledFormatHasSourceBoundContentAndVisibleReaderChrome() = runEvidence()

    @Test(timeout = 110_000)
    fun bundledOdtNormalSelectionCopiesMeasuredWord() = runEvidence("odt")

    @Test(timeout = 110_000)
    fun bundledEpubNormalSelectionCopiesMeasuredWord() = runEvidence("epub")

    @Test(timeout = 110_000)
    fun bundledPptxDarkZoomPreservesAuthoredColorsAndCopiesWord() = runEvidence("pptx", pptxDarkZoom = true)

    @SdkSuppress(minSdkVersion = 29) // Uses the committed-frame callback.
    @Test(timeout = 110_000)
    fun bundledPptxRetainedDarkFitAndZoomKeepPaperInkAndCopyWord() =
        runEvidence("pptx", pptxDarkZoom = true, requirePptxSemantic = true)

    @Test(timeout = 60_000)
    fun bundledPptxNormalSelectionCopiesAcrossTitleAndBodyShapes(): Unit =
        verifyBundledNormalRange("pptx", PPTX_SHA, PPTX_CROSS_SHAPE_COPY)

    @Test(timeout = 60_000)
    fun bundledPptxWordGeometryIsAvailableWithoutVisibleTextPrefetch() {
        val deadline = SystemClock.uptimeMillis() + 50_000
        val example = ExampleDocuments.list(instrumentation.targetContext).single { it.extension == "pptx" }
        assertEquals(PPTX_SHA, example.sha256)
        ReaderPersistenceTest().Fixture().use { fixture ->
            // A real opened source, with no laid-out page view to populate optional metadata.
            fixture.launch(width = 0)
            fixture.act { it.openExample(example) }
            fixture.await { !it.loading && it.documentHash == PPTX_SHA }
            var epoch = 0L
            fixture.act {
                epoch = it.documentId
                assertNull(it.pageText[0])
                assertTrue(requireNotNull(it.info).supportsPointSelection)
            }
            val layout = readPptxLayout(fixture.reader, epoch, deadline, JSONObject(), "withoutPrefetch")
            fixture.act { reader ->
                val text = layout.current(reader)
                val start = text.text.indexOf("AllDoc")
                assertTrue(start >= 0)
                assertTrue((start until start + 6).all { unit ->
                    text.selectionBoxes.any { unit >= it.start && unit < it.end }
                })
                assertNull("The direct read must not populate the optional page-text map", reader.pageText[0])
            }
        }
    }

    private data class AuthoredNormalRange(val sourceSha256: String, val expectedCopy: String,
        val expectedFidelity: String?, val expectedEngineFormat: String, val slideMime: String? = null,
        val odfMime: String? = null)

    internal fun verifyBundledSlideRange(extension: String, mime: String, sha256: String) {
        org.junit.Assume.assumeTrue(Build.VERSION.SDK_INT >= 26)
        require(extension in setOf("pptm", "ppsx", "ppsm", "potx", "potm"))
        runEvidence(extension, authoredRange = AuthoredNormalRange(sha256, PPTX_CROSS_SHAPE_COPY,
            "VISUAL_BEST_EFFORT", "PPTX", slideMime = mime))
    }

    internal fun verifyBundledOdfRange(extension: String, mime: String, sha256: String) {
        val subtype = when (extension) {
            "ott" -> "text-template"
            "odm" -> "text-master"
            "oth" -> "text-web"
            "otp" -> "presentation-template"
            "otg" -> "graphics-template"
            else -> error("Unsupported bundled ODF range: $extension")
        }
        val packageMime = "application/vnd.oasis.opendocument.$subtype"
        assertEquals(packageMime, mime)
        val format = when (extension) {
            "otp" -> "ODP"
            "otg" -> "ODG"
            else -> "ODT"
        }
        val fidelity = if (format == "ODP") "POSITIONED_TEXT" else "TEXT_STRUCTURE"
        runEvidence(extension, authoredRange = AuthoredNormalRange(sha256, "AllDoc field guide\nFive",
            fidelity, format, odfMime = packageMime))
    }

    internal fun verifyBundledNormalRange(extension: String, sourceSha256: String, expectedCopy: String,
        expectedFidelity: String? = null, expectedEngineFormat: String = extension.uppercase()) {
        require(expectedCopy.startsWith("AllDoc ") && '\n' in expectedCopy)
        runEvidence(extension, authoredRange = AuthoredNormalRange(sourceSha256, expectedCopy, expectedFidelity, expectedEngineFormat))
    }

    @Test(timeout = 60_000)
    fun binaryWordTemplateNormalCopiesHeadingIntoBodyWithExplicitMime() {
        runEvidence("dot", authoredRange = AuthoredNormalRange(
            "359cc470afa181ea0e81e646947ab9732884ce937c0fb7cc4bda435e5ca30af1",
            "AllDoc field guide\nFive", "TEXT_STRUCTURE", "DOC"), binaryWordTemplate = true)
    }

    @Test(timeout = 65_000)
    fun adaptiveOdtHeadingAndBodyKeepMeasuredInkThroughTouchZoom() =
        runEvidence("odt", reflowZoomSha = "4f8182e98a4fbf49b87fc9b8db1026bb2bd901bd8a309634ffaffb3dde5c617c")

    @Test(timeout = 65_000)
    fun adaptiveEpubHeadingAndBodyKeepMeasuredInkThroughTouchZoom() =
        runEvidence("epub", reflowZoomSha = "e201bf1b2bb23250bfb05c485f308b0ace04aa9396f3f2a201c6a947ceaf516d")

    @Test(timeout = 65_000)
    fun adaptiveRtfBoldAndBodyKeepMeasuredInkThroughTouchZoom() =
        runEvidence("rtf", reflowZoomSha = "269af983ea0cd45ee7feefe84cbb0e795b70704538f049a8b74f6aa6dd29f12b")

    // Distinct combined selectors. Existing standalone zoom selectors keep their original scope.
    @Test(timeout = 65_000)
    fun adaptiveEpubPictureTouchZoomThenVisibleSelectionCopyPreservesPaint() =
        runEvidence("epub", reflowZoomSha = "9647e99b4c117d8eba5b8256ced2df9367e0390c37f82dc5d61d4b09243bf424",
            reflowSelectionCopy = true)

    @Test(timeout = 65_000)
    fun adaptiveOdtTouchZoomThenVisibleSelectionCopyPreservesInkAndSpacing() =
        runEvidence("odt", reflowZoomSha = "4f8182e98a4fbf49b87fc9b8db1026bb2bd901bd8a309634ffaffb3dde5c617c",
            reflowSelectionCopy = true)

    @Test(timeout = 65_000)
    fun adaptiveRtfPictureTouchZoomThenVisibleSelectionCopyPreservesPaint() =
        runEvidence("rtf", reflowZoomSha = "69cfe8f4fc84818f39ec258e01a0509f7031b42a6cc8e3fc1232f28146df79eb",
            reflowSelectionCopy = true)

    private fun reflowHandlesAvailable(root: Rect, complete: List<Boolean>,
        artwork: List<Rect>, hits: List<Rect>): Boolean =
        complete.size == 2 && complete.all { it } && artwork.size == 2 && hits.size == 2 &&
            (artwork + hits).all { !it.isEmpty && root.contains(it) }

    private fun reflowVisibleHandleEnvelope(artwork: Rect, root: Rect): Rect =
        Rect(artwork).apply {
            inset(-2, -2)
            // The extra occlusion margin is not artwork and cannot paint outside the capture.
            if (!intersect(root)) setEmpty()
        }

    private fun reflowControlGeometry(selected: Rect, interior: Rect, outside: List<Rect>,
        toolbarBody: Rect, toolbarShadow: Rect, paintedHandles: List<Rect>, hitHandles: List<Rect>): JSONObject {
        require(paintedHandles.size == 2 && hitHandles.size == 2)
        val probes = outside + interior
        val controls = listOf(Triple("toolbar", "paint", toolbarBody), Triple("toolbar-shadow", "shadow-envelope", toolbarShadow)) +
            paintedHandles.mapIndexed { i, r -> Triple("${if (i == 0) "start" else "end"}-artwork", "paint", r) } +
            hitHandles.mapIndexed { i, r -> Triple("${if (i == 0) "start" else "end"}-hit-target", "hit-target", r) }
        val intersections = JSONArray()
        val blockers = JSONArray()
        controls.forEach { (name, role, rect) -> probes.forEachIndexed { index, probe ->
            if (Rect.intersects(rect, probe)) {
                val overlap = Rect(rect).apply { intersect(probe) }
                val blocking = role == "paint" || role == "shadow-envelope" && index == probes.lastIndex
                val row = JSONObject().put("control", name).put("role", role).put("probeIndex", index)
                    .put("probeRole", if (index == probes.lastIndex) "selected-interior" else "outside-selection")
                    .put("intersection", overlap.toShortString()).put("blocking", blocking)
                intersections.put(row)
                if (blocking) blockers.put(row)
            }
        } }
        outside.forEachIndexed { index, probe -> if (Rect.intersects(probe, selected)) {
            blockers.put(JSONObject().put("control", "selected-range").put("role", "selection")
                .put("probeIndex", index).put("intersection", Rect(probe).apply { intersect(selected) }.toShortString()))
        } }
        return JSONObject().put("schema", 1).put("coordinateSpace", "reader-capture")
            .put("selectedBounds", selected.toShortString()).put("selectedInterior", interior.toShortString())
            .put("probeBounds", JSONArray(probes.map { it.toShortString() }))
            .put("controls", JSONArray(controls.map { (name, role, rect) -> JSONObject()
                .put("name", name).put("role", role).put("bounds", rect.toShortString()) }))
            .put("intersections", intersections).put("blockingIntersections", blockers)
    }

    @Test fun reflowControlWitnessSeparatesPaintHitTargetsAndShadowWithoutDroppingProbes() {
        val selected = Rect(100, 100, 160, 124)
        val interior = Rect(115, 106, 145, 118)
        val outside = listOf(Rect(70, 100, 95, 115), Rect(20, 160, 30, 170))
        val paint = listOf(Rect(85, 124, 100, 138), Rect(160, 124, 175, 138))
        val hit = listOf(Rect(65, 105, 130, 165), Rect(130, 105, 195, 165))
        fun evidence(body: Rect = Rect(80, 60, 180, 90), shadow: Rect = Rect(70, 50, 190, 103),
            grips: List<Rect> = paint) = reflowControlGeometry(selected, interior, outside, body, shadow, grips, hit)
        val clear = evidence()
        assertEquals("Retain both complete outside probes and the selected interior", 3, clear.getJSONArray("probeBounds").length())
        assertEquals("Transparent hit extent/conservative outside shadow is not painted occlusion", 0,
            clear.getJSONArray("blockingIntersections").length())
        val overlaps = clear.getJSONArray("intersections")
        assertTrue((0 until overlaps.length()).any { overlaps.getJSONObject(it).getString("role") == "hit-target" &&
            overlaps.getJSONObject(it).getString("probeRole") == "selected-interior" })
        assertTrue((0 until overlaps.length()).any { overlaps.getJSONObject(it).getString("role") == "shadow-envelope" &&
            overlaps.getJSONObject(it).getString("probeRole") == "outside-selection" })
        for ((name, blocked) in listOf(
            "toolbar" to evidence(body = Rect(75, 100, 145, 115)),
            "toolbar-shadow" to evidence(shadow = Rect(70, 50, 190, 112)),
            "start-artwork" to evidence(grips = listOf(Rect(110, 105, 125, 115), paint[1])))) {
            val rows = blocked.getJSONArray("blockingIntersections")
            assertTrue("Diagnose the exact painted control before failure: $name", (0 until rows.length()).any {
                rows.getJSONObject(it).getString("control") == name && rows.getJSONObject(it).has("intersection") })
        }
        val imageCovered = reflowControlGeometry(selected, interior, listOf(Rect(258, 619, 261, 622)),
            Rect(192, 568, 673, 694), Rect(166, 542, 699, 720), paint, hit)
        assertTrue("Actual RTF picture obstruction must still fail", imageCovered.getJSONArray("blockingIntersections").length() > 0)
        // Exact EPUB failure geometry: raw end bounds meet x=947; only the test's margin crossed it.
        val edgeRoot = Rect(0, 0, 947, 2400)
        val edgeArtwork = listOf(Rect(537, 562, 654, 621), Rect(831, 562, 947, 621))
        val edgeHits = listOf(Rect(532, 528, 659, 655), Rect(825, 528, 947, 655))
        assertTrue("Complete edge-fitted artwork and exact accessible targets remain available",
            reflowHandlesAvailable(edgeRoot, listOf(true, true), edgeArtwork, edgeHits))
        assertEquals("Keep the full two-pixel visible occlusion margin", Rect(829, 560, 947, 623),
            reflowVisibleHandleEnvelope(edgeArtwork[1], edgeRoot))
        assertFalse("An incomplete drawable must still fail",
            reflowHandlesAvailable(edgeRoot, listOf(true, false), edgeArtwork, edgeHits))
        assertFalse("A real artwork overflow must still fail even though its margin is intersected",
            reflowHandlesAvailable(edgeRoot, listOf(true, true),
                listOf(edgeArtwork[0], Rect(831, 562, 948, 621)), edgeHits))
        assertFalse("A real accessible target overflow must still fail",
            reflowHandlesAvailable(edgeRoot, listOf(true, true), edgeArtwork,
                listOf(edgeHits[0], Rect(825, 528, 948, 655))))
        val paddedEdge = reflowControlGeometry(selected, interior, listOf(Rect(829, 560, 830, 561)),
            Rect(80, 60, 180, 90), Rect(70, 50, 190, 103),
            edgeArtwork.map { reflowVisibleHandleEnvelope(it, edgeRoot) }, edgeHits)
        assertTrue("Even a probe in the retained two-pixel margin must still be blocked",
            paddedEdge.getJSONArray("blockingIntersections").length() > 0)
    }

    private fun runEvidence(selectionExtension: String? = null, pptxDarkZoom: Boolean = false,
        authoredRange: AuthoredNormalRange? = null, reflowZoomSha: String? = null,
        binaryWordTemplate: Boolean = false, requirePptxSemantic: Boolean = false,
        reflowSelectionCopy: Boolean = false) {
        // Every no-extra range selector owns its own nonce. Collector selectors still
        // take the caller's explicit format options and nonce.
        val args = if (authoredRange != null) Bundle().apply {
            putString("alldocExampleExtensions", requireNotNull(selectionExtension))
            putString("alldocEvidenceNonce", java.util.UUID.randomUUID().toString().replace("-", ""))
            putString("alldocReaderAppTheme", "light")
            putString("alldocReaderWidthDp", "360")
        } else InstrumentationRegistry.getArguments()
        val examples = ExampleDocuments.list(instrumentation.targetContext)
        // A missing argument never silently runs the whole catalog or picks a default format.
        val extension = requireNotNull(args.getString("alldocExampleExtensions"))
        require(extension in examples.map { it.extension } && ',' !in extension) {
            "alldocExampleExtensions must select exactly one known lowercase extension"
        }
        if (selectionExtension != null) require(extension == selectionExtension) {
            "The exact selection method requires its matching bundled extension"
        }
        if (reflowSelectionCopy) require(reflowZoomSha != null && authoredRange == null &&
            !binaryWordTemplate && !pptxDarkZoom && extension in listOf("epub", "odt", "rtf"))
        val pictureFixture = reflowSelectionCopy && extension in listOf("epub", "rtf")
        // The registered .dot example is Graphviz. This retained binary Word asset
        // must exercise ordinary URI/MIME admission, not example catalog dispatch.
        val example = if (binaryWordTemplate) {
            require(extension == "dot" && authoredRange != null && !pptxDarkZoom && reflowZoomSha == null)
            examples.single { it.extension == "doc" }.copy(
                id = "retained-word-template-dot", asset = "examples/office/office-guide.dot",
                extension = "dot", mime = "application/msword", bytes = 10_240L,
                sha256 = "359cc470afa181ea0e81e646947ab9732884ce937c0fb7cc4bda435e5ca30af1")
        } else examples.single { it.extension == extension }.let { bundled ->
            if (!pictureFixture) bundled else bundled.copy(id = "retained-reflow-picture-$extension",
                asset = "reflow-picture/office-guide.$extension",
                bytes = if (extension == "epub") 1741L else 470L, sha256 = requireNotNull(reflowZoomSha))
        }
        (authoredRange?.slideMime ?: authoredRange?.odfMime)?.let { mime ->
            assertEquals("examples/office/office-guide.$extension", example.asset)
            assertEquals(mime, example.mime)
        }
        val nonce = requireNotNull(args.getString("alldocEvidenceNonce"))
        require(nonce.matches(Regex("[0-9a-fA-F]{8,64}"))) { "Expected an 8–64 digit hexadecimal evidence nonce" }
        val theme = when (args.getString("alldocReaderAppTheme")) {
            "light" -> AppTheme.LIGHT
            "dark" -> AppTheme.DARK
            else -> error("alldocReaderAppTheme must explicitly be light or dark")
        }
        val widthDp = requireNotNull(args.getString("alldocReaderWidthDp")?.toIntOrNull())
        require(widthDp in 240..1200) { "Owned reader width must be 240–1200dp and fit the Activity" }
        val savePng = when (args.getString("alldocReaderSavePng")) {
            null, "false" -> false
            "true" -> true
            else -> error("alldocReaderSavePng must be true or false")
        }
        val documentMode = when (args.getString("alldocDocumentReadingMode")) {
            null, "ORIGINAL" -> ReadingMode.ORIGINAL
            "ADAPTIVE" -> ReadingMode.ADAPTIVE
            "INVERT" -> ReadingMode.INVERT
            else -> error("alldocDocumentReadingMode must be ORIGINAL, ADAPTIVE or INVERT")
        }
        val appTint = when (args.getString("alldocReaderTint")) {
            null, "false" -> false
            "true" -> true
            else -> error("alldocReaderTint must be true or false")
        }
        if (reflowZoomSha != null) {
            if (reflowSelectionCopy) require(widthDp == 360)
            require(theme == AppTheme.DARK && documentMode == ReadingMode.ADAPTIVE && !appTint && savePng)
            require(example.sha256 == reflowZoomSha)
        }
        if (pptxDarkZoom) {
            require(theme == AppTheme.DARK && documentMode == ReadingMode.ORIGINAL && !appTint && savePng)
            require(example.sha256 == PPTX_SHA)
        }
        if (authoredRange != null) {
            require(documentMode == ReadingMode.ORIGINAL && !appTint && example.sha256 == authoredRange.sourceSha256)
        }
        val documentSettings = ThemeSettings(documentMode, paper = false, tint = false)
        val directory = File(instrumentation.targetContext.cacheDir, "reader-format-ui-$nonce")
        check(directory.mkdir()) { "Evidence nonce must be fresh" }
        val receipt = JSONObject().put("schema", 1).put("nonce", nonce)
            .put("extension", extension).put("family",
                if (binaryWordTemplate) "word" else requireNotNull(DocumentFormats.find(example.name)).id)
            .put("example", example.name).put("sourceSha256", example.sha256)
            .put("appTheme", theme.name).put("appTint", appTint).put("appPaper", false)
            .put("documentMode", documentMode.name).put("documentPaper", false).put("documentTint", false)
            .put("requestedWidthDp", widthDp).put("status", "failed")
            .put("scope", "one_source_bound_reader_window_not_full_format_or_performance_qualification")
        val deadline = SystemClock.uptimeMillis() + if (authoredRange != null) 40_000 else 60_000
        try {
            ReaderPersistenceTest().Fixture().use { fixture ->
                fixture.store.saveCopySettings(CopySettings(enabled = false))
                val appearance = AppAppearance(theme, paper = false, tint = appTint)
                AppAppearanceStore(fixture.context).writeAppearance(appearance)
                val source = if (binaryWordTemplate || pictureFixture) File(fixture.context.root, example.name).also { file ->
                    check(file.createNewFile()) { "Ordinary URI fixture must be fresh" }
                    val assets = if (pictureFixture) instrumentation.context.assets else instrumentation.targetContext.assets
                    assets.open(example.asset).use { input ->
                        file.outputStream().use { output -> input.copyTo(output) }
                    }
                    assertEquals(example.bytes, file.length())
                    assertTrue("Pinned fixture bytes required before open",
                        sourceState(file, example.sha256).getBoolean("matchesExpected"))
                    receipt.put("admission", "ordinary_uri_explicit_mime")
                        .put("sourceUri", Uri.fromFile(file).toString()).put("mimeHint", example.mime)
                } else File(fixture.context.filesDir, "examples/${example.name}")
                fixture.launch(width = 0)
                launchReaderTestActivity().use { scenario ->
                    var route: NativeReaderDocumentRoute? = null
                    var collector: Job? = null
                    var stopBinding: (() -> Unit)? = null
                    var expectedWidth = 0
                    fun observe(stage: String) {
                        try {
                            observeReadiness(stage, fixture.reader, route, expectedWidth, example.sha256,
                                appearance, documentSettings, receipt)
                        } catch (error: Exception) {
                            receipt.put("readinessObservationError", JSONObject().put("stage", stage).put("error", error.toString()))
                        }
                    }
                    try {
                        lateinit var host: FrameLayout
                        scenario.onActivity { activity ->
                            activity.verifyTestDisplay()
                            expectedWidth = (widthDp * activity.resources.displayMetrics.density).toInt()
                            host = FrameLayout(activity)
                            val mounted = NativeReaderDocumentRoute(activity, fixture.reader,
                                { error("Unexpected Home navigation") }, { error("Unexpected panel: $it") },
                                { error("Unexpected share") })
                            route = mounted
                            host.addView(mounted.view, FrameLayout.LayoutParams(expectedWidth, -1))
                            activity.setContentView(host)
                            var bindPending = false
                            var bindingClosed = false
                            val bind = Runnable {
                                bindPending = false
                                if (!bindingClosed && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                                    mounted.bind(true)
                                }
                            }
                            fun scheduleBind() {
                                if (bindingClosed || bindPending) return
                                bindPending = true
                                mounted.view.postOnAnimation(bind)
                            }
                            stopBinding = {
                                bindingClosed = true
                                mounted.view.removeCallbacks(bind)
                                bindPending = false
                            }
                            collector = activity.lifecycleScope.launch {
                                activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                                    try { fixture.reader.changes.collect { scheduleBind() } }
                                    finally {
                                        mounted.view.removeCallbacks(bind)
                                        bindPending = false
                                    }
                                }
                            }
                            mounted.bind(true)
                            if (binaryWordTemplate || pictureFixture) fixture.reader.open(Uri.fromFile(source), mimeHint = example.mime)
                            else fixture.reader.openExample(example)
                        }
                        val mounted = requireNotNull(route)
                        await(scenario, deadline, "Selected example did not load", observe = { observe("Selected example did not load") }) {
                            val reader = fixture.reader
                            assertNull(reader.error)
                            reader.documentHash == example.sha256 && reader.info != null && !reader.loading &&
                                reader.appAppearance == appearance && host.width > 0
                        }
                        receipt.put("sourceBefore", sourceState(source, example.sha256))
                        assertTrue("Materialized source does not match catalog", receipt.getJSONObject("sourceBefore").optBoolean("matchesExpected"))
                        authoredRange?.odfMime?.let { expected ->
                            val detected = DocumentProbe.file(source) { false }
                            assertFalse(detected.inconclusive)
                            assertEquals(expected, detected.mime)
                            val routed = requireNotNull(DocumentProbe.openingName(example.name, example.mime, detected))
                            assertEquals(expected, DocumentFormats.mimeType(routed))
                            receipt.put("probedMime", detected.mime).put("routedName", routed)
                        }
                        scenario.onActivity {
                            assertTrue("Requested width does not fit; do not change device display settings", expectedWidth <= host.width)
                            fixture.reader.setAppearance(documentSettings)
                        }
                        await(scenario, deadline, "Reader has no completed visible content", observe = { observe("Reader has no completed visible content") }) {
                            val reader = fixture.reader
                            assertNull(reader.error)
                            val ready = !reader.loading && !reader.pageLoading && !reader.textLoading &&
                                !reader.sheetsLoading && reader.sheetsError == null && when {
                                    reader.sheetMode -> reader.sheetFrame != null
                                    reader.info?.continuous == true || reader.textMode -> reader.text != null
                                    else -> reader.bitmap != null && completedVisiblePages(mounted.view, reader.documentId, receipt) != null
                                }
                            ready && mounted.view.isShown && mounted.view.width == expectedWidth && mounted.view.height > 0
                        }
                        var epoch = 0L
                        var windowed = false
                        scenario.onActivity {
                            val reader = fixture.reader
                            epoch = reader.documentId
                            windowed = reader.info!!.windowedText
                            if (binaryWordTemplate) {
                                assertEquals(Uri.fromFile(source), reader.source)
                                assertEquals("DOC", reader.info!!.format)
                                assertEquals("application/msword", reader.info!!.mimeType)
                                receipt.put("engineMime", reader.info!!.mimeType)
                            }
                            authoredRange?.expectedFidelity?.let { expected ->
                                val info = requireNotNull(reader.info)
                                assertEquals(authoredRange.expectedEngineFormat, info.format)
                                assertEquals(expected, info.fidelity)
                                authoredRange.odfMime?.let { mime ->
                                    assertEquals(mime, info.mimeType)
                                    receipt.put("engineMime", info.mimeType)
                                }
                                assertTrue("The routed page must expose measured cached text", info.supportsPageText)
                                if (authoredRange.slideMime != null) {
                                    assertEquals("application/vnd.openxmlformats-officedocument.presentationml.presentation", info.mimeType)
                                    assertTrue(info.supportsPointSelection)
                                    assertNotNull(reader.documentFontGeneration)
                                    assertEquals(documentSettings, reader.appearanceForControls)
                                } else assertFalse(info.supportsPointSelection)
                            }
                            assertEquals(example.name, reader.currentTitle)
                            assertTrue("Authored-content oracle unavailable; visual preview alone is not a content pass",
                                reader.info!!.textAvailable || reader.info!!.reflowable)
                            receipt.put("documentEpoch", epoch).put("engineFormat", reader.info!!.format)
                                .put("fidelity", reader.info!!.fidelity).put("pageCount", reader.info!!.pageCount)
                            if (!windowed) reader.loadText(epoch)
                        }
                        val expectedText = if (binaryWordTemplate) "AllDoc" else when (extension) {
                            "mmd", "mermaid" -> "Review"
                            "dot" -> "preview"
                            "gv" -> "review"
                            "tex" -> "An integral measures the area"
                            else -> "AllDoc"
                        }
                        if (windowed) {
                            val found = runBlocking {
                                withTimeout((deadline - SystemClock.uptimeMillis()).coerceAtLeast(1)) {
                                    withContext(Dispatchers.Main.immediate) {
                                        fixture.reader.findWholeText(expectedText, 0, epoch)
                                    }
                                }
                            }
                            assertTrue("Expected authored text absent", found != null && found.totalCount > 0)
                            receipt.put("contentOracle", "same_owner_whole_text_search").put("matchCount", found!!.totalCount)
                        } else {
                            await(scenario, deadline, "Authored text was not available through the live reader", observe = { observe("Authored text was not available through the live reader") }) {
                                assertNull(fixture.reader.error)
                                !fixture.reader.textLoading && fixture.reader.text != null
                            }
                            scenario.onActivity {
                                assertTrue("Expected authored text absent", fixture.reader.text!!.contains(expectedText, ignoreCase = true))
                            }
                            receipt.put("contentOracle", "same_owner_reader_text")
                        }
                        receipt.put("expectedText", expectedText)
                        await(scenario, deadline, "Reader did not settle after content verification", observe = { observe("Reader did not settle after content verification") }) {
                            val reader = fixture.reader
                            assertNull(reader.error)
                            reader.documentId == epoch && !reader.loading && !reader.pageLoading &&
                                !reader.textLoading && !reader.sheetsLoading &&
                                (reader.sheetMode || reader.info?.continuous == true || reader.textMode ||
                                    completedVisiblePages(mounted.view, epoch, receipt) != null)
                        }
                        val originalLayout = if (pptxDarkZoom)
                            readPptxLayout(fixture.reader, epoch, deadline, receipt, "originalFit") else null
                        var body = Rect()
                        scenario.onActivity { activity ->
                            activity.verifyTestDisplay()
                            assertTrue("Reader Activity must own the focused window", activity.window.decorView.hasWindowFocus())
                            val reader = fixture.reader
                            assertEquals(epoch, reader.documentId)
                            assertEquals(example.sha256, reader.documentHash)
                            assertEquals(appearance, reader.appAppearance)
                            assertEquals(documentSettings, reader.appearanceForControls)
                            assertEquals(NativeReaderTheme.palette(activity, appearance).background,
                                (mounted.view.background as ColorDrawable).color)
                            val views = all(mounted.view)
                            val home = views.single { it.isShown && it.contentDescription?.toString() == "Home" }
                            val title = views.filterIsInstance<TextView>().single { it.isShown && it.text.toString() == example.name }
                            val chrome = views.filterIsInstance<NativeDocumentChrome>().single { it.isShown }
                            assertTrue(home.isEnabled)
                            assertFalse("Reader title overlaps Home", Rect.intersects(bounds(home), bounds(title)))
                            val surface = views.first { it.isShown && when {
                                reader.sheetMode -> it is NativeWorksheetHost
                                reader.info?.continuous == true || reader.textMode -> it is NativeReaderTextView
                                else -> it is NativeReaderPages
                            } }
                            body = bounds(surface)
                            // Exclude the actual chrome bands from the document-pixel check.
                            body.top = maxOf(body.top, bounds(readerChromeBar(chrome, Gravity.TOP)).bottom)
                            val dock = readerChromeBar(chrome, Gravity.BOTTOM)
                            if (dock.isShown && dock.height > 0) body.bottom = minOf(body.bottom, bounds(dock).top)
                            assertTrue("No exposed document area", body.width() > 0 && body.height() > 0)
                            val origin = bounds(mounted.view)
                            body.offset(-origin.left, -origin.top)
                            receipt.put("viewWidthPx", mounted.view.width).put("viewHeightPx", mounted.view.height)
                                .put("displayId", mounted.view.display?.displayId).put("surface", surface.javaClass.simpleName)
                                .put("homeBounds", bounds(home).toShortString()).put("titleBounds", bounds(title).toShortString())
                                .put("bodyBoundsInCapture", body.toShortString())
                            if (surface is NativeReaderPages) {
                                receipt.put("pageDraw", requireNotNull(completedVisiblePages(mounted.view, epoch, receipt)) {
                                    "An exposed reader page has not completed its current image draw"
                                })
                            }
                        }
                        // This bundled TeX article has two authored display formulas. Prose is
                        // available before either diagram row publishes its formula raster.
                        val checkTexFormulas = extension == "tex" && example.name == "integral-and-series.tex"
                        var texFrames: List<TexFormulaFrame>? = null
                        if (checkTexFormulas) {
                            val message = "The bundled integral and series did not both render in the visible reader"
                            await(scenario, deadline, message, observe = { observe(message) }) {
                                assertEquals(epoch, fixture.reader.documentId)
                                assertEquals(example.sha256, fixture.reader.documentHash)
                                assertEquals(listOf("math", "math"),
                                    fixture.reader.markdown?.diagrams()?.map { it.engine })
                                texFrames = texFormulaFrames(mounted.view, body, receipt)
                                texFrames != null
                            }
                            awaitTexFrameCommit(scenario, mounted.view, deadline) {
                                assertEquals("Formula raster changed before the committed frame", texFrames,
                                    texFormulaFrames(mounted.view, body, receipt))
                            }
                        }
                        var originalProbe: PptxPixelProbe? = null
                        var capturePageSignature: String? = null
                        val bitmap = capture(scenario, mounted.view) {
                            val reader = fixture.reader
                            assertEquals(epoch, reader.documentId)
                            assertEquals(example.sha256, reader.documentHash)
                            assertEquals(appearance, reader.appAppearance)
                            assertEquals(documentSettings, reader.appearanceForControls)
                            texFrames?.let {
                                assertTrue("TeX formula evidence deadline elapsed", SystemClock.uptimeMillis() < deadline)
                                assertEquals("Visible formula rasters changed around PixelCopy", it,
                                    texFormulaFrames(mounted.view, body, receipt))
                            }
                            if (pptxDarkZoom) {
                                val probe = pptxPixelProbe(mounted, reader, requireNotNull(originalLayout))
                                originalProbe?.let { assertEquals("PPTX sample geometry changed across PixelCopy", it, probe) }
                                originalProbe = probe
                            }
                            if (!reader.sheetMode && reader.info?.continuous != true && !reader.textMode) {
                                val frame = requireNotNull(completedVisiblePages(mounted.view, epoch, receipt)) {
                                    "Exposed pages stopped being ready around PixelCopy"
                                }
                                val signature = frame.getJSONArray("exposedPageIndexes").toString() +
                                    frame.getString("exposedViewportInWindow") +
                                    frame.getJSONArray("exposedPageBoundsInWindow").toString()
                                capturePageSignature?.let { assertEquals("Visible geometry changed during capture", it, signature) }
                                capturePageSignature = signature
                                receipt.put("pageDraw", frame)
                            }
                        }
                        try {
                            texFrames?.let { assertTexFormulaPixels(bitmap, it, receipt) }
                            val colors = HashSet<Int>()
                            for (y in body.top.coerceAtLeast(0) until body.bottom.coerceAtMost(bitmap.height) step 4)
                                for (x in body.left.coerceAtLeast(0) until body.right.coerceAtMost(bitmap.width) step 4)
                                    colors += bitmap.getPixel(x, y)
                            if (savePng) {
                                val png = File(directory, "reader.png")
                                check(png.createNewFile())
                                png.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                                receipt.put("png", JSONObject().put("path", "cache/${directory.name}/${png.name}")
                                    .put("bytes", png.length()).put("sha256", sha(png.readBytes())))
                            }
                            receipt.put("sampledBodyColors", colors.size)
                            assertTrue("Reader document area is uniform", colors.size > 1)
                            if (pptxDarkZoom) {
                                pptxTitlePixels(bitmap, requireNotNull(originalProbe), 0xff235d75.toInt(),
                                    JSONObject().also { receipt.put("pptxOriginalPixels", it) })
                            }
                        } finally { bitmap.recycle() }
                        scenario.onActivity {
                            assertEquals(epoch, fixture.reader.documentId)
                            assertEquals(example.sha256, fixture.reader.documentHash)
                            assertNull(fixture.reader.error)
                        }
                        if (pptxDarkZoom) verifyPptxDarkZoom(scenario, fixture.reader, mounted, epoch,
                            example.sha256, deadline, receipt, directory, requirePptxSemantic)
                        else if (reflowZoomSha != null) verifyReflowTouchZoom(scenario, fixture.reader, mounted, epoch,
                            extension, documentSettings, deadline, receipt, directory, reflowSelectionCopy, pictureFixture)
                        else if (selectionExtension != null) {
                            val crossShapeLayout = if (authoredRange != null && (extension == "pptx" || authoredRange.slideMime != null))
                                readPptxLayout(fixture.reader, epoch, deadline, receipt, "normalCrossShape", authoredRange.sourceSha256) else null
                            verifyNormalSelectionCopy(scenario, fixture.reader, mounted, epoch, example.sha256,
                                deadline, receipt, crossShapeLayout, authoredRange?.expectedCopy,
                                useOwnedRangeClipboard = authoredRange?.expectedFidelity != null,
                                expectedSource = if (binaryWordTemplate) Uri.fromFile(source) else null)
                        }
                        receipt.put("sourceAfter", sourceState(source, example.sha256))
                        assertTrue("Reading changed the bundled source", receipt.getJSONObject("sourceAfter").optBoolean("matchesExpected"))
                        if (reflowSelectionCopy) assertEquals(receipt.getJSONObject("sourceBefore").toString(),
                            receipt.getJSONObject("sourceAfter").toString())
                    } catch (failure: Throwable) {
                        receipt.put("status", "failed").put("failureType", failure.javaClass.name).put("failure", failure.message)
                        receipt.optJSONObject("pptxDarkZoom")?.put("status", "failed")
                        receipt.optJSONObject("reflowZoomSelectionCopy")?.put("status", "failed")
                        // Stay inside ActivityScenario/Fixture ownership. Do not require the failing readiness gate.
                        try {
                            lateinit var target: View
                            scenario.onActivity { activity ->
                                observe("failure-before-capture")
                                activity.verifyTestDisplay()
                                assertTrue("Failure capture must remain in the owned focused Activity", activity.window.decorView.hasWindowFocus())
                                target = activity.window.decorView
                            }
                            val failed = capture(scenario, target) {
                                assertTrue("Failure capture lost owned window", target.isShown && target.hasWindowFocus())
                            }
                            try {
                                val png = File(directory, "failure.png")
                                check(png.createNewFile())
                                png.outputStream().use { check(failed.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                                receipt.put("failurePng", JSONObject().put("path", "cache/${directory.name}/${png.name}")
                                    .put("bytes", png.length()).put("sha256", sha(png.readBytes()))
                                    .put("scope", "owned_activity_failure_state_not_settled_or_initial_loading"))
                            } finally { failed.recycle() }
                            scenario.onActivity { observe("failure-after-capture") }
                        } catch (captureFailure: Throwable) {
                            receipt.put("failureCaptureError", captureFailure.toString())
                            if (captureFailure !== failure) failure.addSuppressed(captureFailure)
                        }
                        throw failure
                    } finally {
                        // Fixture.close removes this private directory; read it while still owned and alive.
                        if (!receipt.has("sourceAfter")) receipt.put("sourceAfter", sourceState(source, example.sha256))
                        scenario.onActivity {
                            stopBinding?.invoke()
                            collector?.cancel()
                            route?.dispose()
                        }
                    }
                }
            }
            receipt.put("status", "passed")
        } catch (failure: Throwable) {
            receipt.put("failureType", failure.javaClass.name).put("failure", failure.message)
            throw failure
        } finally {
            File(directory, "receipt.json").writeText(receipt.toString(2))
            instrumentation.sendStatus(2, Bundle().apply {
                putString("stream", "ALLDOC_READER_FORMAT_UI $receipt\n")
            })
        }
    }

    private fun verifyReflowTouchZoom(scenario: ActivityScenario<ReaderTestActivity>, reader: ReaderModel,
        route: NativeReaderDocumentRoute, epoch: Long, extension: String, settings: ThemeSettings, deadline: Long,
        receipt: JSONObject, directory: File, combinedCopy: Boolean = false, pictureFixture: Boolean = false) {
        lateinit var pages: NativeReaderPages
        scenario.onActivity {
            pages = all(route.view).filterIsInstance<NativeReaderPages>().single { it.isShown }
            reader.requestPageText(0, epoch)
        }
        await(scenario, deadline, "Missing measured $extension text", {}) { reader.pageText[0]?.scope == PageTextScope.MEASURED }
        lateinit var layout: PageText
        scenario.onActivity { layout = requireNotNull(reader.pageText[0]) }
        val bodyWord = when (extension) {
            "epub" -> "A"
            "rtf" -> "Normal"
            "odt" -> "Five"
            else -> error("Missing measured zoom fixture for $extension")
        }
        val words = listOf("AllDoc", bodyWord)
        val boxes = words.map { word -> layout.boxes.single { layout.text.substring(it.start, it.end) == word } }
        // Both probes begin a line in these pinned left-to-right fixtures. The middle
        // of the authored space after each word must stay paper through the zoom.
        val gaps = boxes.map { word ->
            val next = layout.boxes.single { it.start == word.end + 1 }
            check(layout.text[word.end] == ' ' && next.top == word.top && next.left > word.right)
            val inset = (next.left - word.right) / 3f
            val verticalInset = (word.bottom - word.top) / 4f
            word.copy(left = word.right + inset, right = next.left - inset,
                top = word.top + verticalInset, bottom = word.bottom - verticalInset)
        }
        val combined = if (combinedCopy) JSONObject().put("status", "pending").put("expectedCopy", "guide")
            .put("scope", "same Adaptive Dark source: touch 2x, visible logical word selection, visible Copy, exact outside-selection probes")
            .put("pictureFixture", pictureFixture).put("captures", JSONArray())
            .also { receipt.put("reflowZoomSelectionCopy", it) } else null
        var originalClip: ClipData? = null
        var combinedWindow: Rect? = null
        val picturePoints = mutableListOf<android.graphics.PointF>()
        var pictureFitBase: ReaderPageImage? = null
        // Independent authored checker literals, shared by the unchanged EPUB/RTF PNG fixtures.
        val pictureColors = listOf(0xffe8290b.toInt(), 0xff0862ce.toInt(), 0xff0862ce.toInt(), 0xffe8290b.toInt())
        if (combinedCopy) scenario.onActivity { activity ->
            combinedWindow = bounds(route.view)
            val clipboard = activity.getSystemService(ClipboardManager::class.java)
            originalClip = clipboard.primaryClip
            check(originalClip != null || !clipboard.hasPrimaryClip()) { "Unreadable original clipboard" }
            check(originalClip?.let { clip -> (0 until clip.itemCount).all { i ->
                clip.getItemAt(i).let { it.uri == null && it.intent == null && it.text != null }
            } } != false) { "A restorable plain-text clipboard is required" }
            if (pictureFixture) {
                val base = requireNotNull(reader.pageImages[0]); pictureFitBase = base
                val raster = base.bitmap
                val colored = Rect(raster.width, raster.height, 0, 0)
                for (y in 0 until raster.height) for (x in 0 until raster.width) {
                    val color = raster.getPixel(x, y)
                    if (kotlin.math.abs(Color.red(color) - Color.blue(color)) > 100) {
                        colored.left = minOf(colored.left, x); colored.top = minOf(colored.top, y)
                        colored.right = maxOf(colored.right, x + 1); colored.bottom = maxOf(colored.bottom, y + 1)
                    }
                }
                check(colored.width() >= 20 && colored.height() >= 20) { "Authored checker missing at fit" }
                repeat(4) { i -> picturePoints += android.graphics.PointF(
                    (colored.left + colored.width() * if (i % 2 == 0) .25f else .75f) / raster.width,
                    (colored.top + colored.height() * if (i < 2) .25f else .75f) / raster.height) }
                combined!!.put("fitPictureBoundsInBase", colored.toShortString())
                    .put("pictureSourcePoints", JSONArray(picturePoints.map { JSONArray(listOf(it.x, it.y)) }))
            }
        }
        val selectedBox = if (combinedCopy) layout.boxes.single { layout.text.substring(it.start, it.end) == "guide" } else null
        val palette = DocumentColors.palette(settings)
        val observations = JSONArray().also { receipt.put("${extension}WindowZoom", it) }
        data class Sample(val epoch: Long, val scale: Float, val rects: List<Rect>, val safe: Rect, val page: Rect,
            val offsetX: Int, val offsetY: Int, val base: ReaderPageImage, val bitmapWidth: Int,
            val detail: ReaderPageDetail?, val localDraw: List<String>)
        // Keep the last native base observed at the 2x pose for bounded failure diagnostics.
        val zoomBase = JSONObject().also { receipt.put("${extension}ZoomBaseAdmission", it) }
        fun stamp(zoom: Float, fit: Sample?): Sample? {
            assertEquals(epoch, reader.documentId)
            assertEquals(receipt.getString("sourceSha256"), reader.documentHash)
            assertNull(reader.error)
            if (reader.pageLoading || reader.viewport.zoom != zoom || pages.displayedPagePose(0) != reader.viewport ||
                reader.effectiveSettings != settings || reader.pageText[0] != layout) return null
            val base = reader.pageImages[0] ?: return null
            val bitmap = base.bitmap
            if (bitmap.isRecycled) return null
            if (fit != null) {
                // The double-tap settles before ReaderModel schedules the budgeted zoom tier.
                // pageLoading can already be false while the placed fit raster still owns the page.
                val upgraded = base !== fit.base && bitmap !== fit.base.bitmap &&
                    base.renderWidth > fit.base.renderWidth && bitmap.width > fit.bitmapWidth
                zoomBase.put("fitRequestedWidth", fit.base.renderWidth).put("fitBitmapWidth", fit.bitmapWidth)
                    .put("shownRequestedWidth", base.renderWidth).put("shownBitmapWidth", bitmap.width)
                    .put("largerBasePublished", upgraded)
                if (!upgraded) return null
            }
            val drawn = completedVisiblePages(route.view, epoch, receipt) ?: return null
            if (!readerVisibleDrawsCompleted(drawn, epoch, listOf(0))) return null
            val geometry = pages.pageGeometry(0) ?: return null
            val page = pages.layoutManager?.findViewByPosition(0) ?: return null
            val rows = drawn.getJSONArray("pages")
            val draw = (0 until rows.length()).map { rows.getJSONObject(it) }.single { it.getInt("page") == 0 }
                .getJSONObject("draw").getJSONObject("lastCompletedImageDraw")
            val drawnBase = draw.getJSONObject("base")
            val drawnBitmap = drawnBase.getJSONObject("bitmap")
            if (pages.displayedPageBitmap(0) !== bitmap ||
                drawnBase.getInt("wrapperTag") != System.identityHashCode(base) ||
                drawnBase.getInt("requestedWidth") != base.renderWidth ||
                drawnBitmap.getInt("identityTag") != System.identityHashCode(bitmap) ||
                drawnBitmap.getInt("generationId") != bitmap.generationId ||
                drawnBitmap.getInt("width") != bitmap.width || drawnBitmap.getInt("height") != bitmap.height) return null
            val detail = reader.pageDetails[0]
            draw.optJSONObject("detail")?.let { drawnDetail ->
                if (detail == null || detail.bitmap.isRecycled) return null
                val raster = drawnDetail.getJSONObject("bitmap")
                if (drawnDetail.getInt("wrapperTag") != System.identityHashCode(detail) ||
                    raster.getInt("identityTag") != System.identityHashCode(detail.bitmap) ||
                    raster.getInt("generationId") != detail.bitmap.generationId) return null
            }
            val completed = draw.getJSONObject("geometry")
            if (listOf("scale" to geometry.scale, "centerX" to geometry.centerX, "centerY" to geometry.centerY,
                    "sourceLeft" to geometry.source.left, "sourceTop" to geometry.source.top,
                    "sourceRight" to geometry.source.right, "sourceBottom" to geometry.source.bottom,
                    "fullHeight" to geometry.fullHeight).any { (k,v) ->
                    completed.getJSONObject(k).getInt("rawBits") != v.toRawBits() }) return null
            check(geometry.rotation == 0 && completed.getInt("rotation") == 0)
            val at = bounds(page)
            val root = bounds(route.view)
            val viewport = bounds(pages)
            val rects = (boxes + gaps).map { box ->
                val a = geometry.itemAt(box.left, box.top * geometry.fullHeight)
                val b = geometry.itemAt(box.right, box.bottom * geometry.fullHeight)
                Rect(kotlin.math.floor(a.x + at.left).toInt(), kotlin.math.floor(a.y + at.top).toInt(),
                    kotlin.math.ceil(b.x + at.left).toInt(), kotlin.math.ceil(b.y + at.top).toInt()).also {
                    requireExposedPageRect(route, pages, it)
                    it.offset(-root.left, -root.top)
                }
            }
            val extraRects = picturePoints.map { point ->
                val atPoint = geometry.itemAt(point.x, point.y * geometry.fullHeight)
                val x = (atPoint.x + at.left).toInt(); val y = (atPoint.y + at.top).toInt()
                Rect(x - 1, y - 1, x + 2, y + 2)
            } + listOfNotNull(selectedBox?.let { box ->
                val a = geometry.itemAt(box.left, box.top * geometry.fullHeight)
                val b = geometry.itemAt(box.right, box.bottom * geometry.fullHeight)
                Rect(kotlin.math.floor(a.x + at.left).toInt(), kotlin.math.floor(a.y + at.top).toInt(),
                    kotlin.math.ceil(b.x + at.left).toInt(), kotlin.math.ceil(b.y + at.top).toInt())
            })
            extraRects.forEach { requireExposedPageRect(route, pages, it); it.offset(-root.left, -root.top) }
            val safe = requireNotNull(clippedBounds(pages))
            check(safe.intersect(requireNotNull(clippedBounds(route.view))))
            val chrome = all(route.view).filterIsInstance<NativeDocumentChrome>().single { it.isShown }
            safe.top = maxOf(safe.top, bounds(readerChromeBar(chrome, Gravity.TOP)).bottom)
            val dock = readerChromeBar(chrome, Gravity.BOTTOM)
            if (dock.isShown) safe.bottom = minOf(safe.bottom, bounds(dock).top)
            safe.offset(-root.left, -root.top)
            val pageRect = Rect(at).apply { offset(-root.left, -root.top) }
            val local = listOf("geometry", "pose", "bounds", "base", "detail", "positionRevision")
                .map { draw.get(it).toString() }
            return Sample(drawn.getLong("publicationEpoch"), geometry.scale, rects + extraRects, safe, pageRect,
                root.left - viewport.left, root.top - viewport.top, base, bitmap.width, detail, local)
        }
        var zoomPixels: List<IntArray>? = null
        // A fixed inner word region separates painted selection from endpoint grip artwork.
        fun selectedInkRegion(rect: Rect) = Rect(rect).apply { inset(width() / 4, height() / 4) }
        fun pixels(bitmap: Bitmap, rect: Rect) = IntArray(rect.width() * rect.height()).also {
            bitmap.getPixels(it, 0, rect.width(), rect.left, rect.top, rect.width(), rect.height())
        }
        fun sample(label: String, zoom: Float, fit: Sample? = null, extraCheck: (Sample) -> Unit = {}): Sample {
            var frozen: Sample? = null
            val bitmap = capture(scenario, route.view, deadline, ready = { stamp(zoom, fit) != null }) {
                val current = requireNotNull(stamp(zoom, fit)) { "$extension current completed frame unavailable at $label" }
                frozen?.let {
                    assertEquals("$extension publication changed during $label capture", it.epoch, current.epoch)
                    assertSame("$extension base changed during $label capture", it.base, current.base)
                    assertSame("$extension detail changed during $label capture", it.detail, current.detail)
                    assertEquals("$extension completed draw or geometry changed during $label capture", it, current)
                }
                if (combinedCopy) {
                    assertTrue(route.view.isAttachedToWindow && route.view.hasWindowFocus())
                    assertEquals(combinedWindow, bounds(route.view))
                    assertEquals(AppAppearance(AppTheme.DARK, paper = false, tint = false), reader.appAppearance)
                    if (label != "selected-before-copy") assertFalse(pages.hasActiveSelection(epoch))
                    if (label == "fit" && pictureFixture) assertSame(pictureFitBase, current.base)
                }
                extraCheck(current)
                frozen = current
            }
            try {
                val png = File(directory, "$extension-$label.png")
                check(png.createNewFile())
                png.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                val frame = requireNotNull(frozen)
                val rois = JSONArray()
                val row = JSONObject().put("stage", label).put("zoom", zoom.toDouble())
                    .put("publication", frame.epoch).put("png", png.name).put("sha256", sha(png.readBytes()))
                    .put("baseRequestedWidth", frame.base.renderWidth).put("baseBitmapWidth", frame.bitmapWidth)
                    .put("inkArgb", palette.foreground).put("paperArgb", palette.background).put("words", rois)
                (if (label == "fit" || label == "touch-zoom") observations else combined!!.getJSONArray("captures")).put(row)
                for (i in words.indices) {
                    val rect = frame.rects[i]
                    val gap = frame.rects[words.size + i]
                    val pixels = IntArray(rect.width() * rect.height())
                    bitmap.getPixels(pixels, 0, rect.width(), rect.left, rect.top, rect.width(), rect.height())
                    val ink = pixels.count { inOpaqueRange(it, palette.foreground, palette.foreground) }
                    val paper = pixels.count { inOpaqueRange(it, palette.background, palette.background) }
                    val gapIsPaper = (gap.top until gap.bottom).all { y ->
                        (gap.left until gap.right).all { x ->
                            inOpaqueRange(bitmap.getPixel(x, y), palette.background, palette.background)
                        }
                    }
                    rois.put(JSONObject().put("word", words[i]).put("bounds", rect.toShortString())
                        .put("solidInk", ink).put("paper", paper)
                        .put("spaceBounds", gap.toShortString()).put("spaceIsPaper", gapIsPaper))
                    assertTrue("$label ${words[i]} lacks measured ink or paper: $rois", ink >= 10 && paper >= 10)
                    assertTrue("$label ${words[i]} has reversed polarity or a painted space: $rois",
                        paper > ink && gapIsPaper)
                }
                if (combinedCopy) {
                    val comparisonRects = frame.rects.mapIndexed { index, rect ->
                        if (index == frame.rects.lastIndex) selectedInkRegion(rect) else rect
                    }
                    row.put("probeBounds", JSONArray(comparisonRects.map { it.toShortString() }))
                    val picture = JSONArray().also { row.put("authoredPictureSamples", it) }
                    picturePoints.indices.forEach { i ->
                        val rect = frame.rects[words.size * 2 + i]
                        val actual = pixels(bitmap, rect)
                        picture.put(JSONObject().put("bounds", rect.toShortString()).put("expectedArgb", pictureColors[i])
                            .put("pixels", JSONArray(actual.toList())))
                        assertTrue("$label authored checker color changed", actual.all { inOpaqueRange(it, pictureColors[i], pictureColors[i]) })
                    }
                    val currentPixels = comparisonRects.map { pixels(bitmap, it) }
                    if (label == "touch-zoom") zoomPixels = currentPixels
                    else if (label == "selected-before-copy" || label == "after-copy") {
                        val reference = requireNotNull(zoomPixels)
                        val counts = JSONArray().also { row.put("changedPixelsByProbe", it) }
                        currentPixels.forEachIndexed { i, actual ->
                            val expected = reference[i]; assertEquals(expected.size, actual.size)
                            val changed = actual.indices.count { actual[it] != expected[it] }
                            counts.put(changed)
                            if (label == "selected-before-copy" && i == currentPixels.lastIndex)
                                assertTrue("Logical selection must visibly paint the selected word", changed >= 10)
                            else assertEquals("$label changed an unoccluded text/space/picture probe", 0, changed)
                        }
                    }
                }
                return frame
            } finally { bitmap.recycle() }
        }
        val fit = sample("fit", 1f)
        // For 2x about p, each observed edge e lands at 2e-p.
        val wordsBounds = Rect(fit.rects.first()).apply { fit.rects.drop(1).forEach { union(it) } }
        val safe = Rect(fit.safe).apply { inset(3, 3) }
        val touch = Rect(safe)
        check(touch.intersect(fit.page))
        fun pivot(lo: Int, hi: Int, safeLo: Int, safeHi: Int, touchLo: Int, touchHi: Int): Float {
            val lower = maxOf(touchLo + 1, 2 * hi - safeHi)
            val upper = minOf(touchHi - 1, 2 * lo - safeLo)
            check(lower <= upper) { "No exposed 2x pivot for both measured $extension words" }
            return (lower + upper) / 2f
        }
        val px = pivot(wordsBounds.left, wordsBounds.right, safe.left, safe.right, touch.left, touch.right)
        val py = pivot(wordsBounds.top, wordsBounds.bottom, safe.top, safe.bottom, touch.top, touch.bottom)
        receipt.put("${extension}PivotInCapture", JSONArray(listOf(px.toDouble(), py.toDouble())))
            .put("${extension}SafeFitBounds", safe.toShortString())
        val x = px + fit.offsetX; val y = py + fit.offsetY
        var down = 0L
        var pressed = false
        fun touch(action: Int) = scenario.onActivity { activity ->
            activity.verifyTestDisplay()
            check(reader.documentId == epoch && pages.hasWindowFocus() && pages.isAttachedToWindow)
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
            try { check(pages.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
        var failure: Throwable? = null
        try {
            repeat(2) { i ->
                if (i != 0) {
                    SystemClock.sleep(80)
                    check(SystemClock.uptimeMillis() - down < ViewConfiguration.getDoubleTapTimeout())
                }
                down = SystemClock.uptimeMillis(); pressed = true
                touch(MotionEvent.ACTION_DOWN); touch(MotionEvent.ACTION_UP); pressed = false
            }
        } catch (caught: Throwable) { failure = caught; throw caught }
        finally { if (pressed) try { touch(MotionEvent.ACTION_CANCEL) }
            catch (cleanup: Throwable) { failure?.addSuppressed(cleanup) ?: throw cleanup } }
        fun owner(activity: ReaderTestActivity) {
            activity.verifyTestDisplay()
            check(activity.window.decorView.isAttachedToWindow && activity.window.decorView.hasWindowFocus())
            assertSame(activity.window.decorView, pages.rootView)
            assertEquals(combinedWindow, bounds(route.view))
            assertEquals(epoch, reader.documentId); assertEquals(receipt.getString("sourceSha256"), reader.documentHash)
            assertEquals(AppAppearance(AppTheme.DARK, paper = false, tint = false), reader.appAppearance)
            assertEquals(settings, reader.effectiveSettings); assertNull(reader.error)
            assertFalse(reader.textMode); assertFalse(reader.sheetMode); assertFalse(reader.horizontalPages)
            assertEquals(2f, reader.viewport.zoom, 0f)
        }
        fun longPressGuide(frame: Sample, selected: () -> Boolean) {
            var pressed = false
            var down = 0L
            val hitX = frame.rects.last().exactCenterX() + frame.offsetX
            val hitY = frame.rects.last().exactCenterY() + frame.offsetY
            fun event(action: Int) {
                val e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, hitX, hitY, 0)
                try { check(pages.dispatchTouchEvent(e)) } finally { e.recycle() }
            }
            var failure: Throwable? = null
            try {
                scenario.onActivity { activity ->
                    owner(activity)
                    val current = requireNotNull(stamp(2f, fit))
                    assertTrue(current.epoch >= frame.epoch)
                    assertSame(frame.base, current.base); assertSame(frame.detail, current.detail)
                    assertEquals(frame.copy(epoch = current.epoch), current)
                    check(!pages.hasActiveSelection(epoch))
                    down = SystemClock.uptimeMillis(); pressed = true; event(MotionEvent.ACTION_DOWN)
                }
                await(scenario, deadline, "Real long press must select the exact measured guide range", {}) { selected() }
                scenario.onActivity { activity -> owner(activity); event(MotionEvent.ACTION_UP); pressed = false }
            } catch (caught: Throwable) { failure = caught; throw caught }
            finally { if (pressed) try { scenario.onActivity { event(MotionEvent.ACTION_CANCEL) } }
                catch (cleanup: Throwable) { failure?.addSuppressed(cleanup) ?: throw cleanup } }
        }
        if (combinedCopy) {
            // A normal selection measures the actual toolbar before any 2x comparison baseline.
            // Clear it, perform at most one ordinary drag, and never search captured pixels for a pass.
            var planning: Sample? = null
            await(scenario, deadline, "Settled 2x source before selection pose planning", {}) {
                stamp(2f, fit)?.also { planning = it } != null
            }
            val initial = requireNotNull(planning)
            val field = NativeReaderPages::class.java.getDeclaredField("selection").apply { isAccessible = true }
            val guideStart = normalRangeStart(layout, "guide")
            fun planningSelection(): Boolean {
                val c = field.get(pages) as? NativePageSelectionController ?: return false
                val range = c.rangeOn(0) ?: return false
                return c.canCopy && !c.multiplePages && range.cachedPage === layout && range.page == 0 &&
                    range.startOffset == guideStart && range.endOffset == guideStart + 5 &&
                    range.text == "guide" && c.copyText == "guide"
            }
            longPressGuide(initial, ::planningSelection)
            await(scenario, deadline, "Measure the visible production Copy toolbar before baseline", {}) {
                planningSelection() && all(route.view.rootView).singleOrNull {
                    it.isShown && it.accessibilityPaneTitle?.toString() == "Text selection actions"
                }?.let { !it.isLayoutRequested && it.height > 0 &&
                    nativeTestTextAction(it, "Copy")?.let { copy -> copy.isShown && copy.isEnabled &&
                        copy.isClickable && !copy.isLayoutRequested && nativeTestBounds(copy) != null } == true } == true
            }
            var travel = 0f
            var requiredTop = 0
            var touchTopOffset = 0
            val plan = JSONObject().put("scope", "one preliminary guide selection, clear, at most one user pan before 2x baseline")
                .also { combined!!.put("preBaselinePose", it) }
            scenario.onActivity { activity ->
                owner(activity); check(planningSelection())
                val current = requireNotNull(stamp(2f, fit))
                assertEquals(initial.copy(epoch = current.epoch), current)
                val toolbar = all(route.view.rootView).single { it.isShown &&
                    it.accessibilityPaneTitle?.toString() == "Text selection actions" }
                val page = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                val provider = requireNotNull(nativeTestSelectionHandleProvider(page))
                val screen = IntArray(2).also(page::getLocationOnScreen)
                val window = IntArray(2).also(page::getLocationInWindow)
                val root = bounds(route.view)
                val touchBounds = (1..2).map { id ->
                    val node = requireNotNull(provider.createAccessibilityNodeInfo(id))
                    try {
                        check(node.isVisibleToUser)
                        Rect().also(node::getBoundsInScreen).apply {
                            offset(window[0] - screen[0] - root.left, window[1] - screen[1] - root.top)
                        }
                    } finally { @Suppress("DEPRECATION") node.recycle() }
                }
                val exclusionTop = minOf(initial.rects.last().top, touchBounds.minOf { it.top })
                touchTopOffset = exclusionTop - initial.rects.last().top
                val gap = pages.context.readerDp(8)
                // Production reserves one viewport gap and one selection gap above the toolbar.
                val state = NativeReaderPages::class.java.getDeclaredField("state").apply { isAccessible = true }
                    .get(pages) as NativeReaderPagesState
                val viewportTop = maxOf(initial.safe.top, bounds(pages).top - root.top + state.selectionInsets.top)
                requiredTop = viewportTop + gap * 2 + toolbar.height + 2
                val needed = (requiredTop - exclusionTop).coerceAtLeast(0)
                travel = if (needed == 0) 0f else maxOf(needed, ViewConfiguration.get(pages.context).scaledTouchSlop + 1).toFloat()
                plan.put("initialSelectedBounds", initial.rects.last().toShortString())
                    .put("initialHitBounds", JSONArray(touchBounds.map { it.toShortString() }))
                    .put("safeBounds", initial.safe.toShortString()).put("toolbarHeight", toolbar.height)
                    .put("selectionInsetsTop", state.selectionInsets.top).put("toolbarViewportTop", viewportTop)
                    .put("productionGap", gap).put("requiredExclusionTop", requiredTop).put("requestedPanDy", travel)
                assertTrue(requireNotNull(nativeTestAction(pages, "Clear text selection"))())
                assertFalse(pages.hasActiveSelection(epoch))
            }
            if (travel > 0f) {
                val sx = initial.safe.exactCenterX() + initial.offsetX
                val sy = initial.safe.exactCenterY() + initial.offsetY
                check(sy + travel < initial.safe.bottom + initial.offsetY) { "Planned user drag does not fit the owned viewport" }
                var down = 0L
                var pressed = false
                var failure: Throwable? = null
                fun drag(action: Int, dy: Float) = scenario.onActivity { activity ->
                    owner(activity); check(!pages.hasActiveSelection(epoch))
                    val e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, sx, sy + dy, 0)
                    try { check(pages.dispatchTouchEvent(e)) } finally { e.recycle() }
                }
                try {
                    down = SystemClock.uptimeMillis(); pressed = true; drag(MotionEvent.ACTION_DOWN, 0f)
                    drag(MotionEvent.ACTION_MOVE, travel)
                    // Release a held ordinary drag, not a fling. No direct model/viewport mutation.
                    SystemClock.sleep(160)
                    drag(MotionEvent.ACTION_MOVE, travel)
                    drag(MotionEvent.ACTION_UP, travel); pressed = false
                } catch (caught: Throwable) { failure = caught; throw caught }
                finally { if (pressed) try { drag(MotionEvent.ACTION_CANCEL, travel) }
                    catch (cleanup: Throwable) { failure?.addSuppressed(cleanup) ?: throw cleanup } }
            }
            await(scenario, deadline, "Settled exposed probes after the one planned user pan", {}) {
                stamp(2f, fit)?.also { planning = it } != null
            }
            scenario.onActivity { activity ->
                owner(activity)
                val settled = requireNotNull(stamp(2f, fit))
                plan.put("settledSelectedBounds", settled.rects.last().toShortString())
                    .put("settledProbeBounds", JSONArray(settled.rects.map { it.toShortString() }))
                    .put("achievedExclusionTop", settled.rects.last().top + touchTopOffset)
                    .put("panClamped", settled.rects.last().top - initial.rects.last().top < travel - 2f)
                check(settled.rects.last().top + touchTopOffset >= requiredTop) {
                    "Ordinary pan cannot expose the required toolbar space; no alternate pose search"
                }
                assertFalse(pages.hasActiveSelection(epoch))
                plan.put("status", "ready_for_2x_baseline")
            }
        }
        val enlarged = sample("touch-zoom", 2f, fit)
        assertEquals(2f, enlarged.scale / fit.scale, .03f)
        val spacing = { s: Sample -> s.rects[1].exactCenterY() - s.rects[0].exactCenterY() }
        check(spacing(fit) > 0)
        assertEquals("Measured heading/body displacement must scale together", spacing(fit) * 2, spacing(enlarged), 3f)
        if (combinedCopy) {
            val evidence = requireNotNull(combined)
            val selectionField = NativeReaderPages::class.java.getDeclaredField("selection").apply { isAccessible = true }
            val start = normalRangeStart(layout, "guide")
            var selectedController: NativePageSelectionController? = null
            var generation: Long? = null
            fun samePaint(current: Sample) {
                // Each capture still requires exact before/after equality, including publication.
                // Between captures, allow only a publication counter advance with identical paint/placement.
                assertTrue(current.epoch >= enlarged.epoch)
                assertSame(enlarged.base, current.base); assertSame(enlarged.detail, current.detail)
                assertEquals(enlarged.copy(epoch = current.epoch), current)
            }
            fun selected(freezeIdentity: Boolean = false): Boolean {
                val c = selectionField.get(pages) as? NativePageSelectionController ?: return false
                val range = c.rangeOn(0) ?: return false
                val exact = c.canCopy && !c.multiplePages && range.cachedPage === layout && range.page == 0 &&
                    range.startOffset == start && range.endOffset == start + 5 && range.text == "guide" && c.copyText == "guide"
                // ACTION_UP may finish a legitimate range publication; freeze only the released, captured selection.
                if (exact && freezeIdentity && selectedController == null) { selectedController = c; generation = c.selectionGeneration }
                return exact && (selectedController == null || c === selectedController && generation == c.selectionGeneration)
            }
            longPressGuide(enlarged) { selected() }
            await(scenario, deadline, "Visible enabled Copy toolbar and exact logical range", {}) {
                selected() && nativeTestTextAction(route.view.rootView, "Copy")?.let {
                    it.isShown && it.isEnabled && it.isClickable && !it.isLayoutRequested && nativeTestBounds(it) != null
                } == true
            }
            var selectionWitness: String? = null
            var copyButton: View? = null
            var capturedCopyBounds: Rect? = null
            sample("selected-before-copy", 2f, fit) { frame ->
                samePaint(frame); check(selected(freezeIdentity = true))
                val toolbar = all(route.view.rootView).single { it.isShown &&
                    it.accessibilityPaneTitle?.toString() == "Text selection actions" }
                check(!toolbar.isLayoutRequested)
                val button = requireNotNull(nativeTestTextAction(route.view.rootView, "Copy"))
                check(button.isShown && button.isEnabled && button.isClickable && !button.isLayoutRequested)
                copyButton?.let { assertSame(it, button) }; copyButton = button
                val buttonBounds = requireNotNull(nativeTestBounds(button)).let { Rect().also(it::roundOut) }
                assertEquals("Copy must be fully visible", bounds(button), buttonBounds)
                check(bounds(route.view).contains(buttonBounds)) { "Visible Copy must be inside the captured reader" }
                capturedCopyBounds?.let { assertEquals(it, buttonBounds) }; capturedCopyBounds = buttonBounds
                val toolbarBody = requireNotNull(nativeTestBounds(toolbar)).let { Rect().also(it::roundOut) }
                assertEquals("The toolbar body must be fully exposed", bounds(toolbar), toolbarBody)
                val halo = kotlin.math.ceil(toolbar.elevation * 2f + 2f * toolbar.resources.displayMetrics.density).toInt()
                val toolbarShadow = Rect(toolbarBody).apply { inset(-halo, -halo) }
                val page = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                val provider = requireNotNull(nativeTestSelectionHandleProvider(page))
                val screen = IntArray(2).also(page::getLocationOnScreen)
                val window = IntArray(2).also(page::getLocationInWindow)
                val handleTouches = (1..2).map { id ->
                    val node = requireNotNull(provider.createAccessibilityNodeInfo(id))
                    try {
                        check(node.isVisibleToUser && node.contentDescription?.toString() ==
                            "Selection ${if (id == 1) "start" else "end"} handle")
                        Rect().also(node::getBoundsInScreen).apply {
                            offset(window[0] - screen[0], window[1] - screen[1])
                        }
                    } finally { @Suppress("DEPRECATION") node.recycle() }
                }
                val root = bounds(route.view)
                val grips = page.javaClass.getDeclaredField("handles").apply { isAccessible = true }.get(page) as ReaderSelectionGrips
                val artworkComplete = mutableListOf<Boolean>()
                val rawPaintedHandles = NativeReaderSelectionHandle.entries.map { endpoint ->
                    val painted = android.graphics.RectF()
                    artworkComplete += grips.copyCompleteArtworkBounds(endpoint, painted)
                    Rect().also(painted::roundOut).apply { offset(window[0], window[1]) }
                }
                fun inCapture(rect: Rect) = Rect(rect).apply { offset(-root.left, -root.top) }
                val paintedHandles = rawPaintedHandles.map { reflowVisibleHandleEnvelope(it, root) }
                // Retain unpadded geometry before admission; clipping a margin must never conceal clipped artwork.
                evidence.put("selectionHandleAdmission", JSONObject().put("coordinateSpace", "reader-capture")
                    .put("captureBounds", inCapture(root).toShortString()).put("paintMarginPx", 2)
                    .put("rawArtworkBounds", JSONArray(rawPaintedHandles.map { inCapture(it).toShortString() }))
                    .put("rawHitBounds", JSONArray(handleTouches.map { inCapture(it).toShortString() }))
                    .put("artworkComplete", JSONArray(artworkComplete))
                    .put("rawArtworkInside", JSONArray(rawPaintedHandles.map { !it.isEmpty && root.contains(it) }))
                    .put("rawHitsInside", JSONArray(handleTouches.map { !it.isEmpty && root.contains(it) })))
                val geometry = reflowControlGeometry(frame.rects.last(), selectedInkRegion(frame.rects.last()),
                    frame.rects.dropLast(1), inCapture(toolbarBody), inCapture(toolbarShadow),
                    paintedHandles.map(::inCapture), handleTouches.map(::inCapture))
                    .put("artworkComplete", JSONArray(artworkComplete)).put("copyBoundsInWindow", buttonBounds.toShortString())
                // Serialize named control/probe intersections before asserting, including failed admission.
                evidence.put("selectionControlGeometry", geometry)
                check(reflowHandlesAvailable(root, artworkComplete, rawPaintedHandles, handleTouches)) {
                    "Both complete painted grips and accessible hit targets must remain available"
                }
                check(geometry.getJSONArray("blockingIntersections").length() == 0) {
                    "A required witness has a painted-control/selected-shadow occluder: ${geometry.getJSONArray("blockingIntersections")}"
                }
                // Shadow envelopes are conservative, not painted pixels. Any actual shadow change
                // on an outside probe still fails the unchanged exact per-pixel comparison below.
                val occlusions = (listOf(toolbarBody) + paintedHandles).map(::inCapture)
                val witness = JSONObject().put("startUtf16", start).put("endUtf16", start + 5).put("text", "guide")
                    .put("page", 0).put("generation", generation).put("copyBoundsInWindow", buttonBounds.toShortString())
                    .put("selectedBoundsInCapture", frame.rects.last().toShortString())
                    .put("selectedInkRegionInCapture", selectedInkRegion(frame.rects.last()).toShortString())
                    .put("occlusionsInCapture", JSONArray(occlusions.map { it.toShortString() }))
                    .put("toolbarShadowInCapture", inCapture(toolbarShadow).toShortString())
                    .put("handleTouchBoundsInCapture", JSONArray(handleTouches.map { inCapture(it).toShortString() })).toString()
                selectionWitness?.let { assertEquals("Selection controls/range changed during PixelCopy", it, witness) }
                selectionWitness = witness
                evidence.put("logicalSelection", JSONObject(witness))
            }
            scenario.onActivity { activity ->
                owner(activity); samePaint(requireNotNull(stamp(2f, fit))); check(selected())
                val clipboard = activity.getSystemService(ClipboardManager::class.java)
                val current = clipboard.primaryClip
                check(nativeTestSameRestorableClip(originalClip, current) &&
                    originalClip?.description?.timestamp == current?.description?.timestamp &&
                    (current != null || !clipboard.hasPrimaryClip())) { "Clipboard changed during zoom/selection before our write" }
                // Snapshot authority only after the full phase/admission checks above.
                // Cleanup must still restore our marked clip if the phase deadline or paint fails.
                val copyDecor = activity.window.decorView
                val copyWindowToken = requireNotNull(copyDecor.windowToken)
                val copyDisplayId = requireNotNull(copyDecor.display).displayId
                val copyTaskId = activity.taskId
                val copyKeyguard = activity.getSystemService(android.app.KeyguardManager::class.java)
                fun clipboardOwner() {
                    assertSame(copyDecor, activity.window.decorView)
                    assertSame(copyDecor, pages.rootView)
                    check(activity.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED &&
                        !activity.isFinishing && !activity.isDestroyed)
                    check(activity.taskId == copyTaskId && copyDecor.isAttachedToWindow &&
                        copyDecor.isShown && copyDecor.hasWindowFocus())
                    assertEquals(copyDisplayId, copyDecor.display?.displayId)
                    assertEquals(copyWindowToken, copyDecor.windowToken)
                    check(!copyKeyguard.isDeviceLocked && !copyKeyguard.isKeyguardLocked)
                }
                nativeTestCopyCrossElement(pages, "guide",
                    onRestored = {
                        check(nativeTestSameRestorableClip(originalClip, clipboard.primaryClip) &&
                            (originalClip != null || !clipboard.hasPrimaryClip()))
                        evidence.put("clipboardRestored", true)
                    }, onSentinelWritten = { evidence.put("clipboardWritten", true) },
                    onExactCopy = { evidence.put("copied", "guide").put("exactCopyVerified", true) },
                    copyAction = {
                        owner(activity); samePaint(requireNotNull(stamp(2f, fit))); check(selected())
                        val button = requireNotNull(copyButton)
                        assertSame(button, nativeTestTextAction(route.view.rootView, "Copy"))
                        check(button.isShown && button.isEnabled && button.isClickable && !button.isLayoutRequested)
                        assertEquals(capturedCopyBounds, requireNotNull(nativeTestBounds(button)).let { Rect().also(it::roundOut) })
                        button.performClick()
                    }) { clipboardOwner() }
                check(selected())
                assertTrue(requireNotNull(nativeTestAction(pages, "Clear text selection"))())
                assertFalse(pages.hasActiveSelection(epoch))
            }
            sample("after-copy", 2f, fit) { frame -> samePaint(frame); check(!pages.hasActiveSelection(epoch)) }
            evidence.put("status", "passed").put("visibleCopyVerified", true)
        }
    }

    private fun verifyPptxDarkZoom(scenario: ActivityScenario<ReaderTestActivity>, reader: ReaderModel,
        route: NativeReaderDocumentRoute, epoch: Long, sourceHash: String, deadline: Long,
        receipt: JSONObject, directory: File, requireSemantic: Boolean) {
        val evidence = JSONObject().put("status", "pending").put("page", 0)
            .put("scope", if (requireSemantic)
                "Retained Adaptive Dark fit and zoom; owned panel/ink/paper pixels and measured Copy"
            else "dark app; ORIGINAL fit to ADAPTIVE zoom; page0 and substantial page1 refined rasters in one owned PixelCopy + page0 postzoom copy")
        receipt.put("pptxDarkZoom", evidence)
        lateinit var pages: NativeReaderPages
        lateinit var fitBase: ReaderPageImage
        lateinit var beforeBase: ReaderPageImage
        var beforePublication = 0L
        fun owner(activity: ReaderTestActivity) {
            activity.verifyTestDisplay()
            assertTrue(activity.window.decorView.hasWindowFocus())
            assertEquals(epoch, reader.documentId); assertEquals(sourceHash, reader.documentHash)
            assertEquals(AppTheme.DARK, reader.appAppearance.theme)
            assertFalse(reader.textMode); assertFalse(reader.horizontalPages); assertFalse(reader.sheetMode)
            assertNull(reader.error)
            assertTrue(pages.isAttachedToWindow && pages.isShown)
            assertSame(activity.window.decorView, pages.rootView)
        }
        scenario.onActivity { activity ->
            pages = all(route.view).filterIsInstance<NativeReaderPages>().single { it.isShown }
            owner(activity)
            assertEquals(1f, reader.viewport.zoom, 0f)
            assertEquals(ReadingMode.ORIGINAL, reader.appearanceForControls.mode)
            beforeBase = requireNotNull(reader.pageImages[0])
            beforePublication = requireNotNull(completedVisiblePages(route.view, epoch, receipt)).getLong("publicationEpoch")
            evidence.put("originalPublication", beforePublication)
            reader.setAppearance(ThemeSettings(ReadingMode.ADAPTIVE, paper = false, tint = false), epoch)
            // Existing appearance transition cancels old work and clears old render publications.
            assertNull(reader.pageImages[0]); assertNull(reader.pageDetails[0])
        }
        await(scenario, deadline, "Adaptive PPTX must replace its original publication", observe = {
            evidence.put("adaptiveFrame", completedVisiblePages(route.view, epoch, receipt) ?: JSONObject.NULL)
        }) {
            reader.appearanceForControls == ThemeSettings(ReadingMode.ADAPTIVE, paper = false, tint = false) &&
                reader.pageImages[0]?.let { it !== beforeBase } == true &&
                completedVisiblePages(route.view, epoch, receipt)?.getLong("publicationEpoch")?.let { it > beforePublication } == true
        }
        val fitLayout = readPptxLayout(reader, epoch, deadline, evidence, "adaptiveFit")
        val semanticFitBase = if (requireSemantic) {
            val fit = JSONObject().also { evidence.put("semanticFit", it) }
            var accepted: PptxSemanticFitStamp? = null
            check(SystemClock.uptimeMillis() < deadline)
            val image = copyOwnedCommittedReaderWindow(scenario, route.view, "pptx-semantic-fit",
                { frame -> accepted = frame; frame.window }, minOf(deadline, SystemClock.uptimeMillis() + 3_000)) { activity ->
                owner(activity)
                assertEquals(1f, reader.viewport.zoom, 0f)
                val completed = completedVisiblePages(route.view, epoch, receipt)
                    ?: return@copyOwnedCommittedReaderWindow null
                val base = requireSemanticPptxBase(reader)
                assertSame(base.bitmap, pages.displayedPageBitmap(0))
                assertEquals(reader.viewport, pages.displayedPagePose(0))
                PptxSemanticFitStamp(base, base.bitmap.generationId, reader.viewport,
                    completed.getLong("publicationEpoch"), bounds(route.view),
                    pptxPixelProbe(route, reader, fitLayout, includePaper = true))
            }
            val frame = requireNotNull(accepted)
            try {
                val png = File(directory, "pptx-semantic-fit.png")
                check(png.createNewFile())
                png.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                fit.put("png", JSONObject().put("path", "cache/${directory.name}/${png.name}")
                    .put("bytes", png.length()).put("sha256", sha(png.readBytes())))
                val palette = requireNotNull(frame.base.wordBase).context.palette
                fit.put("publicationEpoch", frame.publication).put("retainedSemantic", true)
                    .put("paperArgb", Integer.toHexString(palette.paper))
                    .put("bodyArgb", Integer.toHexString(palette.body))
                pptxTitlePixels(image, frame.probe, 0xff102934.toInt(), fit)
            } finally { image.recycle() }
            frame.base
        } else null
        var x = 0f; var y = 0f; var down = 0L; var pointerDown = false
        fun dispatch(action: Int) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
            try { assertTrue(pages.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
        var gestureFailure: Throwable? = null
        try {
            scenario.onActivity { activity ->
                owner(activity)
                fitBase = requireNotNull(reader.pageImages[0])
                semanticFitBase?.let { assertSame("Zoom must start from the captured semantic fit", it, fitBase) }
                evidence.put("fitBitmapWidth", fitBase.bitmap.width)
                val word = pptxWordBounds(route, fitLayout.current(reader))
                val root = bounds(route.view); val pageBounds = bounds(pages)
                x = word.exactCenterX() + root.left - pageBounds.left
                y = word.exactCenterY() + root.top - pageBounds.top
                evidence.put("zoomTouchX", x).put("zoomTouchY", y).put("zoomInput", "owned measured-word double tap")
                check(deadline - SystemClock.uptimeMillis() > 1000)
                down = SystemClock.uptimeMillis(); pointerDown = true; dispatch(MotionEvent.ACTION_DOWN)
                dispatch(MotionEvent.ACTION_UP); pointerDown = false
            }
            SystemClock.sleep(80) // Within platform double-tap bounds; no synthetic viewport assignment.
            scenario.onActivity { activity ->
                owner(activity)
                check(SystemClock.uptimeMillis() - down < ViewConfiguration.getDoubleTapTimeout())
                down = SystemClock.uptimeMillis(); pointerDown = true; dispatch(MotionEvent.ACTION_DOWN)
                dispatch(MotionEvent.ACTION_UP); pointerDown = false
            }
        } catch (failure: Throwable) { gestureFailure = failure; throw failure }
        finally {
            if (pointerDown) try { scenario.onActivity { activity -> owner(activity); dispatch(MotionEvent.ACTION_CANCEL) } }
            catch (cleanup: Throwable) { gestureFailure?.let { it.addSuppressed(cleanup) } ?: throw cleanup }
        }
        var settledObservedAt = 0L
        await(scenario, deadline, "PPTX zoom animation must settle within its existing deadline", observe = {}) {
            val demand = readerRenderDemandSnapshot(reader)
            evidence.put("zoomSettleObservation", demand)
            (reader.viewport.zoom == 2f && demand.has("zoomAnimationStart") && demand.isNull("zoomAnimationStart") &&
                !demand.getJSONObject("fieldErrors").has("zoomAnimationStart")).also { settled ->
                if (settled && settledObservedAt == 0L) {
                    settledObservedAt = SystemClock.uptimeMillis()
                    evidence.put("zoomSettledObservedUptimeMs", settledObservedAt)
                        .put("timeScope", "first observed settled zoom to accepted copy readback; observer/layout/copy costs included; not calibrated render or presentation latency")
                }
            }
        }
        await(scenario, deadline, "PPTX zoom must present a refined current raster, not merely update pose", observe = {
            evidence.put("zoom", reader.viewport.zoom).put("detailAvailable", reader.pageDetails[0] != null)
            evidence.put("lastDetailFrame", pptxCompletedZoom(route, reader, epoch, receipt, fitBase) ?: JSONObject.NULL)
        }) { reader.viewport.zoom == 2f && pptxCompletedZoom(route, reader, epoch, receipt, fitBase) != null }
        val zoomLayout = readPptxLayout(reader, epoch, deadline, evidence, "adaptiveZoom")
        fun captureFrame(stage: String): JSONObject? =
            pptxCompletedZoomPair(route, reader, epoch, receipt, fitBase) { reason ->
                if (!evidence.has("firstCaptureRejection")) {
                    val visible = receipt.optJSONObject("lastVisiblePageCheck")
                    val frame = visible?.optJSONObject("rawPageFrame") ?: visible
                    val rows = frame?.optJSONArray("pages")
                    val page = (0 until (rows?.length() ?: 0)).mapNotNull { rows?.optJSONObject(it) }
                        .firstOrNull { it.optInt("page", -1) == 0 }
                    val draw = page?.optJSONObject("draw")?.optJSONObject("lastCompletedImageDraw")
                    val nextPage = (0 until (rows?.length() ?: 0)).mapNotNull { rows?.optJSONObject(it) }
                        .firstOrNull { it.optInt("page", -1) == 1 }
                    val exposed = visible?.optJSONArray("exposedPageIndexes")
                    val firstPendingPage = (0 until (exposed?.length() ?: 0)).map { exposed!!.getInt(it) }
                        .firstOrNull { frame != null && !readerVisibleDrawsCompleted(frame, epoch, listOf(it)) }
                    evidence.put("firstCaptureRejection", JSONObject().put("stage", stage).put("reason", reason)
                        .put("visibleReason", visible?.optString("unavailableReason") ?: "")
                        .put("firstPendingExposedPage", firstPendingPage ?: JSONObject.NULL)
                        .put("framePublicationEpoch", frame?.opt("publicationEpoch") ?: JSONObject.NULL)
                        .put("pageZeroDrawEpoch", draw?.opt("publicationEpoch") ?: JSONObject.NULL)
                        .put("pageZeroCurrentCompleted", page?.optJSONObject("draw")?.opt("currentPageCompleted") ?: JSONObject.NULL)
                        .put("pageZeroLatestCompleted", page?.optJSONObject("draw")?.opt("latestAttemptCompleted") ?: JSONObject.NULL)
                        .put("geometryRevision", reader.slideGeometryRevision(0))
                        .put("pageOneAtRejection", nextPage ?: JSONObject.NULL)
                        .put("drawnBaseTag", draw?.optJSONObject("base")?.opt("wrapperTag") ?: JSONObject.NULL)
                        .put("drawnDetailTag", draw?.optJSONObject("detail")?.opt("wrapperTag") ?: JSONObject.NULL)
                        .put("liveBaseTag", reader.pageImages[0]?.let { System.identityHashCode(it) } ?: JSONObject.NULL)
                        .put("liveDetailTag", reader.pageDetails[0]?.let { System.identityHashCode(it) } ?: JSONObject.NULL))
                }
            }
        val captures = JSONArray().also { evidence.put("zoomCaptureAttempts", it) }
        val (image, accepted) = run {
            repeat(3) { index ->
                check(SystemClock.uptimeMillis() < deadline) { "PPTX zoom capture exceeded its existing deadline" }
                val attempt = JSONObject().put("attempt", index + 1).put("state", "awaiting_admission")
                captures.put(attempt)
                await(scenario, deadline, "PPTX page1 refinement must be ready before reading its layout", observe = {}) {
                    captureFrame("pageOnePreparation") != null
                }
                val nextLayout = readPptxLayoutAttempt(reader, epoch, deadline, attempt, "adaptiveZoomPage1",
                    pageIndex = 1, expectedWord = "Read")
                if (nextLayout == null) {
                    attempt.put("state", "discarded_preparation_revision_changed")
                    assertTrue("No stable page1 layout within the existing capture attempts", index < 2 && SystemClock.uptimeMillis() < deadline)
                    return@repeat
                }
                var before: PptxCaptureStamp? = null
                lateinit var after: PptxCaptureStamp
                var invalidated = false
                val candidate = capture(scenario, route.view, readyDeadline = deadline, ready = {
                    captureFrame("admission") != null
                }) {
                    val previous = before
                    assertEquals(epoch, reader.documentId)
                    assertEquals(AppTheme.DARK, reader.appAppearance.theme)
                    assertEquals(ThemeSettings(ReadingMode.ADAPTIVE, paper = false, tint = false), reader.appearanceForControls)
                    assertEquals(sourceHash, reader.documentHash)
                    zoomLayout.current(reader)
                    if (previous != null) {
                        assertSame(previous.base, reader.pageImages[0])
                        assertSame(previous.detail, reader.pageDetails[0])
                        assertEquals(previous.pose, reader.viewport)
                        assertEquals(previous.window, bounds(route.view))
                        assertEquals(previous.probe,
                            pptxPixelProbe(route, reader, zoomLayout, includePaper = requireSemantic))
                    }
                    val offeredFrame = captureFrame(if (previous == null) "beforeRequest" else "afterCopy")
                    val visible = receipt.getJSONObject("lastVisiblePageCheck")
                    val observedEpoch = (offeredFrame ?: visible.optJSONObject("rawPageFrame") ?: visible).getLong("publicationEpoch")
                    if (previous != null && observedEpoch != previous.epoch) {
                        check(observedEpoch > previous.epoch) { "Unexpected PPTX publication order" }
                        invalidated = true
                        attempt.put("discardReason", "publication_advanced").put("afterPublicationEpoch", observedEpoch)
                            .put("afterPairReady", offeredFrame != null).put("afterVisibleFrame", visible)
                        return@capture // A new page1 draw/layout may still be pending; this image cannot be accepted.
                    }
                    val frame = requireNotNull(offeredFrame)
                    if (previous == null && nextLayout.geometryRevision != reader.slideGeometryRevision(1)) {
                        invalidated = true
                        attempt.put("discardReason", "page1_layout_changed_before_request")
                    }
                    val base = if (requireSemantic) requireSemanticPptxBase(reader) else requireNotNull(reader.pageImages[0])
                    val stamp = PptxCaptureStamp(frame, base, reader.pageDetails[0],
                        reader.viewport, bounds(route.view), pptxPixelProbe(route, reader, zoomLayout, includePaper = requireSemantic),
                        requireNotNull(reader.pageImages[1]), reader.pageDetails[1],
                        if (invalidated) null else pptxPageOneProbe(route, reader, nextLayout))
                    if (previous == null) {
                        before = stamp
                        attempt.put("state", "pixelcopy_requested").put("before", stamp.publication())
                    } else {
                        attempt.put("after", stamp.publication())
                        // Stable publication: both pages must retain their paint state. A stale
                        // pre-request layout consumes a copy but never qualifies it for acceptance.
                        assertSame(previous.base, stamp.base)
                        assertSame(previous.detail, stamp.detail)
                        assertEquals(previous.pose, stamp.pose)
                        assertEquals(previous.window, stamp.window)
                        assertEquals(previous.probe, stamp.probe)
                        assertEquals(previous.pageZero, stamp.pageZero)
                        if (!invalidated) {
                            assertEquals(previous.nextProbe, stamp.nextProbe)
                            assertSame(previous.nextBase, stamp.nextBase)
                            assertSame(previous.nextDetail, stamp.nextDetail)
                            assertEquals(previous.pageOne, stamp.pageOne)
                        }
                        after = stamp
                    }
                }
                val offered = requireNotNull(before).epoch
                if (SystemClock.uptimeMillis() >= deadline) {
                    candidate.recycle()
                    attempt.put("state", "discarded_deadline")
                    throw AssertionError("PPTX zoom capture exceeded its existing deadline")
                }
                if (invalidated) {
                    candidate.recycle()
                    attempt.put("state", "discarded_invalidated_copy")
                    assertTrue("No stable two-page PPTX copy within the existing attempts", index < 2)
                    return@repeat
                }
                check(after.epoch == offered)
                attempt.put("state", "accepted")
                evidence.put("completedZoomDraw", after.frame).put("documentMode", "ADAPTIVE")
                    .put("pageOneAcceptedDraw", after.frame.getJSONObject("qualifiedPage1"))
                    .put("acceptedCopyObservedUptimeMs", after.observedAt)
                    .put("settledObservationToAcceptedCopyMs", after.observedAt - settledObservedAt)
                return@run candidate to after
            }
            error("PPTX zoom capture did not finish")
        }
        try {
            val png = File(directory, "pptx-dark-zoom.png")
            check(png.createNewFile())
            png.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            evidence.put("png", JSONObject().put("path", "cache/${directory.name}/${png.name}")
                .put("bytes", png.length()).put("sha256", sha(png.readBytes())))
            pptxTitlePixels(image, accepted.probe, 0xff102934.toInt(), JSONObject().also { evidence.put("pixels", it) })
            pptxPageOnePixels(image, requireNotNull(accepted.nextProbe), JSONObject().also {
                evidence.put("pageOnePixels", it.put("publicationEpoch", accepted.epoch)
                    .put("pngSha256", evidence.getJSONObject("png").getString("sha256")))
            })
        } finally { image.recycle() }
        verifyNormalSelectionCopy(scenario, reader, route, epoch, sourceHash, deadline, receipt, zoomLayout)
        scenario.onActivity { activity ->
            owner(activity); assertEquals(accepted.pose, reader.viewport)
            assertEquals(ReadingMode.ADAPTIVE, reader.appearanceForControls.mode)
            assertNotNull(pptxCompletedZoom(route, reader, epoch, receipt, fitBase))
            if (requireSemantic) {
                requireSemanticPptxBase(reader)
                evidence.put("retainedSemanticZoom", true)
            }
            evidence.put("status", "passed").put("postzoomCopy", "AllDoc").put("zoomPreservedAfterCopy", true)
        }
    }

    private data class PptxSemanticFitStamp(val base: ReaderPageImage, val generation: Int,
        val pose: app.smallthingz.alldoc.state.ViewportState, val publication: Long, val window: Rect, val probe: PptxPixelProbe)

    private fun requireSemanticPptxBase(reader: ReaderModel): ReaderPageImage {
        assertEquals(ThemeSettings(ReadingMode.ADAPTIVE, paper = false, tint = false), reader.appearanceForControls)
        val image = requireNotNull(reader.pageImages[0])
        assertFalse("An expired slide base cannot witness retained drawing", image.slideBaseExpired)
        val base = requireNotNull(image.wordBase)
        val retained = requireNotNull(base.retained) { "Current slide must use the retained semantic worker" }
        assertTrue("Current slide must admit semantic paint", base.context.semanticApplied)
        assertSame(base.full.stamp, retained.stamp)
        assertSame(base.context, retained.context)
        assertEquals(Color.BLACK, base.full.stamp.palette.paper)
        assertEquals(0xffeeeeee.toInt(), base.full.stamp.palette.body)
        return image
    }

    private class PptxCaptureStamp(val frame: JSONObject, val base: ReaderPageImage, val detail: ReaderPageDetail?,
        val pose: app.smallthingz.alldoc.state.ViewportState, val window: Rect, val probe: PptxPixelProbe,
        val nextBase: ReaderPageImage, val nextDetail: ReaderPageDetail?, val nextProbe: PptxPageOneProbe?) {
        val epoch = frame.getLong("publicationEpoch")
        val observedAt = SystemClock.uptimeMillis()
        // The wrappers and viewport are checked separately. Snapshot the painted local state,
        // including the bitmap generation and tile bounds, without the global map tags.
        val pageZero = listOf("geometry", "pose", "bounds", "base", "detail", "zoomRasterPath", "positionRevision")
            .map { frame.get(it).toString() }
        val pageOne = frame.getJSONObject("qualifiedPage1").let { next ->
            listOf("geometry", "pose", "bounds", "base", "detail", "zoomRasterPath", "positionRevision", "refinementCoverage")
                .map { next.get(it).toString() }
        }

        fun publication() = JSONObject().put("epoch", epoch).put("imagesTag", frame.getInt("imagesTag"))
            .put("detailsTag", frame.getInt("detailsTag"))
            .put("base", frame.getJSONObject("base")).put("detail", frame.get("detail"))
            .put("pageOne", frame.getJSONObject("qualifiedPage1")).put("pageOneProbe", nextProbe?.json() ?: JSONObject.NULL)
            .put("observedUptimeMs", observedAt)
    }

    /** One completed publication snapshot, not the later mutable lastVisiblePageCheck. */
    private fun pptxCompletedZoomPair(route: NativeReaderDocumentRoute, reader: ReaderModel, epoch: Long,
        receipt: JSONObject, fitBase: ReaderPageImage, rejected: (String) -> Unit): JSONObject? {
        val frame = completedVisiblePages(route.view, epoch, receipt) ?: run { rejected("visible_frame_pending"); return null }
        val exposed = frame.getJSONArray("exposedPageIndexes")
        if ((0 until exposed.length()).none { exposed.getInt(it) == 1 }) { rejected("page_one_not_exposed"); return null }
        val first = pptxCompletedZoom(route, reader, epoch, receipt, fitBase, completedFrame = frame, rejected = rejected) ?: return null
        val next = pptxCompletedZoom(route, reader, epoch, receipt, null, pageIndex = 1, completedFrame = frame,
            rejected = { rejected("page_one:$it") }) ?: return null
        return first.put("qualifiedPage1", next)
    }

    private fun pptxCompletedZoom(route: NativeReaderDocumentRoute, reader: ReaderModel, epoch: Long,
        receipt: JSONObject, fitBase: ReaderPageImage?, pageIndex: Int = 0, completedFrame: JSONObject? = null,
        rejected: ((String) -> Unit)? = null): JSONObject? {
        fun reject(reason: String): JSONObject? {
            rejected?.invoke(reason)
            return null
        }
        val frame = completedFrame ?: completedVisiblePages(route.view, epoch, receipt) ?: return reject("visible_frame_pending")
        val pages = all(route.view).filterIsInstance<NativeReaderPages>().single { it.isShown }
        val rows = frame.getJSONArray("pages")
        val row = (0 until rows.length()).map { rows.getJSONObject(it) }.singleOrNull { it.getInt("page") == pageIndex } ?: return reject("page_row_absent")
        val draw = row.optJSONObject("draw")?.optJSONObject("lastCompletedImageDraw") ?: return reject("completed_draw_absent")
        val pose = reader.viewport
        val placed = draw.getJSONObject("pose")
        if (placed.getInt("rotation") != pose.rotation) return reject("pose_rotation")
        for ((name, value) in listOf("zoom" to pose.zoom, "centerX" to pose.centerX, "centerY" to pose.centerY))
            if (placed.getJSONObject(name).getInt("rawBits") != value.toRawBits()) return reject("pose_coordinate")
        val current = reader.pageDetails[pageIndex]
        val base = reader.pageImages[pageIndex] ?: return reject("live_base_absent")
        val liveGeometry = pages.pageGeometry(pageIndex) ?: return reject("live_geometry_absent")
        val placedGeometry = draw.getJSONObject("geometry")
        if (placedGeometry.getInt("rotation") != liveGeometry.rotation) return reject("geometry_rotation")
        for ((name, value) in listOf("sourceLeft" to liveGeometry.source.left, "sourceTop" to liveGeometry.source.top,
            "sourceRight" to liveGeometry.source.right, "sourceBottom" to liveGeometry.source.bottom,
            "centerX" to liveGeometry.centerX, "centerY" to liveGeometry.centerY, "scale" to liveGeometry.scale,
            "fullHeight" to liveGeometry.fullHeight))
            if (placedGeometry.getJSONObject(name).getInt("rawBits") != value.toRawBits()) return reject("geometry_coordinate")
        val child = pages.layoutManager?.findViewByPosition(pageIndex) ?: return reject("visible_child_absent")
        for ((name, value) in listOf("left" to child.left, "top" to child.top, "width" to child.width, "height" to child.height))
            if (draw.getJSONObject("bounds").getInt(name) != value) return reject("child_bounds")
        val publishedBase = row.getJSONObject("publishedBase")
        val publishedBitmap = publishedBase.getJSONObject("bitmap")
        if (base.bitmap.isRecycled || publishedBase.getInt("wrapperTag") != System.identityHashCode(base) ||
            publishedBitmap.getInt("identityTag") != System.identityHashCode(base.bitmap) ||
            publishedBitmap.getInt("generationId") != base.bitmap.generationId ||
            publishedBitmap.getInt("width") != base.bitmap.width || publishedBitmap.getInt("height") != base.bitmap.height) return reject("published_base_identity")
        val wanted = pages.pageVisibleRegion(pageIndex)
        if (current == null) {
            // ReaderModel may refine the entire page at 2x; do not demand a needless tile.
            // Fresh pixels, increased density, and a completed current base draw are all required.
            val geometry = pages.pageGeometry(pageIndex) ?: return reject("refined_geometry_absent")
            if (wanted != null || base.bitmap.isRecycled ||
                (fitBase != null && (base === fitBase || base.bitmap.width <= fitBase.bitmap.width)) ||
                geometry.scale / base.bitmap.width > 1.01f ||
                geometry.scale * geometry.fullHeight / base.bitmap.height > 1.01f ||
                draw.optJSONObject("detail") != null || row.optJSONObject("publishedDetail") != null) return reject("refined_full_page_requirements")
            return draw.put("zoomRasterPath", "refined_full_page").put("refinementCoverage", JSONObject()
                .put("requestedVisibleRegion", JSONObject.NULL).put("fullPageDensityQualified", true)
                .put("displayPixelsPerBitmapX", geometry.scale / base.bitmap.width)
                .put("displayPixelsPerBitmapY", geometry.scale * geometry.fullHeight / base.bitmap.height))
        }
        if (wanted == null || !pageDetailCovers(current.region, wanted, reader.pageDetails.size)) return reject("detail_request_coverage")
        val drawn = draw.optJSONObject("detail") ?: return reject("drawn_detail_absent")
        val published = row.optJSONObject("publishedDetail") ?: return reject("published_detail_absent")
        if (drawn.getInt("wrapperTag") != System.identityHashCode(current) ||
            published.getInt("wrapperTag") != System.identityHashCode(current)) return reject("detail_wrapper_identity")
        val bitmap = drawn.getJSONObject("bitmap"); val publication = published.getJSONObject("bitmap")
        if (current.bitmap.isRecycled || bitmap.getBoolean("recycled") || publication.getBoolean("recycled") ||
            bitmap.getInt("identityTag") != System.identityHashCode(current.bitmap) ||
            bitmap.getInt("generationId") != current.bitmap.generationId ||
            bitmap.getInt("width") != current.bitmap.width || bitmap.getInt("height") != current.bitmap.height ||
            listOf("identityTag", "generationId", "width", "height", "config").any { bitmap.get(it) != publication.get(it) }) return reject("detail_bitmap_identity")
        val region = current.region
        for ((name, value) in listOf("left" to region.left, "top" to region.top, "right" to region.right, "bottom" to region.bottom)) {
            if (drawn.getJSONObject("region").getJSONObject(name).getInt("rawBits") != value.toRawBits() ||
                published.getJSONObject("region").getJSONObject(name).getInt("rawBits") != value.toRawBits()) return reject("detail_region")
        }
        if (drawn.getInt("regionOutputWidth") != region.width || drawn.getInt("regionOutputHeight") != region.height) return reject("detail_output_size")
        val densityX = liveGeometry.scale * (region.right - region.left) / current.bitmap.width
        val densityY = liveGeometry.scale * liveGeometry.fullHeight * (region.bottom - region.top) / current.bitmap.height
        if (pageIndex == 1 && (!densityX.isFinite() || !densityY.isFinite() || densityX <= 0f || densityY <= 0f ||
            densityX > 1.01f || densityY > 1.01f)) return reject("detail_density")
        return draw.put("zoomRasterPath", "viewport_detail").put("refinementCoverage", JSONObject()
            .put("requestedVisibleRegion", JSONObject().put("left", wanted.left).put("top", wanted.top)
                .put("right", wanted.right).put("bottom", wanted.bottom).put("width", wanted.width).put("height", wanted.height))
            .put("coversRequestedVisibleRegion", true).put("displayPixelsPerBitmapX", densityX).put("displayPixelsPerBitmapY", densityY))
    }

    private companion object {
        const val PPTX_SHA = "8f58e1526b6ea5eca5e738dff3a6517c73c9bcd110d211a615565741b1093340"
        // Slide 1, shape 12 is the title and shape 13 begins with the body paragraph.
        const val PPTX_CROSS_SHAPE_COPY = "AllDoc field guide\nFive"
    }

    private data class PptxLayout(val text: PageText, val epoch: Long, val sourceHash: String, val fonts: String?,
        val appearance: ThemeSettings, val zoom: Float, val geometryRevision: Long, val pageIndex: Int = 0) {
        fun current(reader: ReaderModel): PageText {
            assertEquals(epoch, reader.documentId)
            assertEquals(sourceHash, reader.documentHash)
            assertEquals("Slide layout was replaced", geometryRevision, reader.slideGeometryRevision(pageIndex))
            assertEquals(fonts, reader.documentFontGeneration)
            assertEquals(appearance, reader.appearanceForControls)
            assertEquals(zoom, reader.viewport.zoom, 0f)
            return text
        }
    }

    // Called on the instrumentation thread. This is the leased page-text read used by
    // readSelectionPage. It supplies measured coordinates without installing a selection.
    private fun readPptxLayout(reader: ReaderModel, epoch: Long, deadline: Long, evidence: JSONObject,
        stage: String, sourceHash: String = PPTX_SHA): PptxLayout =
        requireNotNull(readPptxLayoutAttempt(reader, epoch, deadline, evidence, stage, sourceHash)) { "Slide layout was replaced at $stage" }

    // Only a demonstrated geometry change is retryable by the page1 capture preparation.
    // Missing text, source/pose changes, cancellation and native exceptions remain failures.
    private fun readPptxLayoutAttempt(reader: ReaderModel, epoch: Long, deadline: Long, evidence: JSONObject,
        stage: String, sourceHash: String = PPTX_SHA, pageIndex: Int = 0, expectedWord: String = "AllDoc"): PptxLayout? = runBlocking {
        withTimeout((deadline - SystemClock.uptimeMillis()).coerceAtLeast(1)) {
            withContext(Dispatchers.Main.immediate) {
                assertEquals(epoch, reader.documentId)
                assertEquals(sourceHash, reader.documentHash)
                val fonts = reader.documentFontGeneration
                val appearance = reader.appearanceForControls
                val zoom = reader.viewport.zoom
                val pose = reader.viewport
                val revision = reader.slideGeometryRevision(pageIndex)
                val observation = JSONObject().put("epoch", epoch).put("sourceSha256", sourceHash)
                    .put("page", pageIndex).put("zoom", zoom).put("mode", appearance.mode.name)
                    .put("optionalCached", pageIndex in reader.pageText)
                evidence.put(stage + "Layout", observation)
                val read = reader.readPageSearchText(pageIndex, epoch)
                assertEquals(epoch, reader.documentId)
                assertEquals(sourceHash, reader.documentHash)
                assertEquals(fonts, reader.documentFontGeneration)
                assertEquals(appearance, reader.appearanceForControls)
                if (pageIndex == 1) assertEquals(pose, reader.viewport)
                else assertEquals(zoom, reader.viewport.zoom, 0f)
                if (revision != reader.slideGeometryRevision(pageIndex)) {
                    observation.put("status", "geometry_changed_during_read").put("beforeRevision", revision)
                        .put("afterRevision", reader.slideGeometryRevision(pageIndex))
                    return@withContext null
                }
                val text = requireNotNull(read) { "Missing PPTX layout at $stage" }
                val layout = PptxLayout(text, epoch, sourceHash, fonts, appearance, zoom, revision, pageIndex)
                layout.current(reader)
                val start = text.text.indexOf(expectedWord)
                val count = if (start < 0) 0 else text.selectionBoxes.count { it.end > start && it.start < start + expectedWord.length }
                observation.put("scope", text.scope.name).put("wordStart", start).put("measuredBoxes", count)
                assertEquals(PageTextScope.MEASURED, text.scope)
                assertTrue("Expected measured $expectedWord geometry at $stage", start >= 0 && count > 0)
                layout
            }
        }
    }

    /** Actual glyph bounds in the owned captured route, after any zoom/layout transition. */
    private fun pptxWordBounds(route: NativeReaderDocumentRoute, text: PageText, pageIndex: Int = 0, word: String = "AllDoc"): Rect {
        val pages = all(route.view).filterIsInstance<NativeReaderPages>().single { it.isShown }
        val start = text.text.indexOf(word)
        check(start >= 0)
        val boxes = text.selectionBoxes.filter { it.end > start && it.start < start + word.length }
        check(boxes.isNotEmpty())
        val geometry = requireNotNull(pages.pageGeometry(pageIndex)); check(geometry.rotation == 0)
        val page = requireNotNull(pages.layoutManager?.findViewByPosition(pageIndex))
        val a = geometry.itemAt(boxes.minOf { it.left }, boxes.minOf { it.top } * geometry.fullHeight)
        val b = geometry.itemAt(boxes.maxOf { it.right }, boxes.maxOf { it.bottom } * geometry.fullHeight)
        val pageBounds = bounds(page)
        val rect = Rect(kotlin.math.floor(pageBounds.left + a.x).toInt(), kotlin.math.floor(pageBounds.top + a.y).toInt(),
            kotlin.math.ceil(pageBounds.left + b.x).toInt(), kotlin.math.ceil(pageBounds.top + b.y).toInt())
        requireExposedPageRect(route, pages, rect)
        val root = bounds(route.view); rect.offset(-root.left, -root.top)
        return rect
    }

    private fun requireExposedPageRect(route: NativeReaderDocumentRoute, pages: NativeReaderPages, rect: Rect) {
        check(!rect.isEmpty && requireNotNull(clippedBounds(pages)).contains(rect) && requireNotNull(clippedBounds(route.view)).contains(rect))
        val chrome = all(route.view).filterIsInstance<NativeDocumentChrome>().single { it.isShown }
        check(rect.top >= bounds(readerChromeBar(chrome, Gravity.TOP)).bottom)
        val dock = readerChromeBar(chrome, Gravity.BOTTOM)
        if (dock.isShown) check(rect.bottom <= bounds(dock).top)
    }

    private data class PptxPixelProbe(val fill: Rect, val word: Rect, val zoom: Float, val paper: Rect? = null)

    private data class PptxPageOneProbe(val title: Rect, val body: Rect, val exposed: Rect,
        val geometryRevision: Long, val zoom: Float) {
        fun json() = JSONObject().put("page", 1).put("titleWord", "Read").put("bodyWord", "Normal")
            .put("titleBoundsInCapture", title.toShortString()).put("bodyBoundsInCapture", body.toShortString())
            .put("exposedBoundsInCapture", exposed.toShortString()).put("geometryRevision", geometryRevision).put("zoom", zoom)
            .put("visibilityRequirement", "fixture page1 title and body word fully exposed; no quality requirement for other slivers")
    }

    private fun pptxPageOneProbe(route: NativeReaderDocumentRoute, reader: ReaderModel, layout: PptxLayout): PptxPageOneProbe {
        assertEquals(1, layout.pageIndex)
        val text = layout.current(reader)
        val title = pptxWordBounds(route, text, 1, "Read")
        val body = pptxWordBounds(route, text, 1, "Normal")
        val pages = all(route.view).filterIsInstance<NativeReaderPages>().single { it.isShown }
        val page = requireNotNull(pages.layoutManager?.findViewByPosition(1))
        val exposed = requireNotNull(clippedBounds(page))
        check(exposed.intersect(requireNotNull(clippedBounds(pages))))
        check(exposed.intersect(requireNotNull(clippedBounds(route.view))))
        val chrome = all(route.view).filterIsInstance<NativeDocumentChrome>().single { it.isShown }
        exposed.top = maxOf(exposed.top, bounds(readerChromeBar(chrome, Gravity.TOP)).bottom)
        val dock = readerChromeBar(chrome, Gravity.BOTTOM)
        if (dock.isShown) exposed.bottom = minOf(exposed.bottom, bounds(dock).top)
        requireExposedPageRect(route, pages, exposed)
        val root = bounds(route.view); exposed.offset(-root.left, -root.top)
        check(exposed.contains(title) && exposed.contains(body))
        return PptxPageOneProbe(title, body, exposed, layout.geometryRevision, reader.viewport.zoom)
    }

    /** Actual accepted window pixels, qualified together with page1's current dense raster. */
    private fun pptxPageOnePixels(bitmap: Bitmap, probe: PptxPageOneProbe, observation: JSONObject) {
        observation.put("probe", probe.json()).put("scope", "measured fixture title/body ink and paper plus same-frame density/coverage; not general sharpness or OCR")
        val rows = JSONArray().also { observation.put("words", it) }
        for ((label, area, expectedInk) in listOf(Triple("Read", probe.title, 0xff102934.toInt()), Triple("Normal", probe.body, null))) {
            check(!area.isEmpty && Rect(0, 0, bitmap.width, bitmap.height).contains(area))
            var ink = 0; var paper = 0
            for (y in area.top until area.bottom) for (x in area.left until area.right) {
                val pixel = bitmap.getPixel(x, y)
                val distance = maxOf(kotlin.math.abs(Color.red(pixel) - 0x18), kotlin.math.abs(Color.green(pixel) - 0xa3),
                    kotlin.math.abs(Color.blue(pixel) - 0x03))
                if (if (expectedInk != null) pixel == expectedInk else distance >= 48) ink++
                if (pixel == 0xff18a303.toInt()) paper++
            }
            rows.put(JSONObject().put("word", label).put("boundsInCapture", area.toShortString())
                .put("inkPixels", ink).put("authoredFillPixels", paper)
                .put("inkRule", expectedInk?.let { "exact_" + Integer.toHexString(it) } ?: "max_rgb_distance_from_authored_green_at_least_48"))
            assertTrue("Page1 $label lacks distinct captured glyph ink and authored fill", ink >= 8 && paper >= 8)
        }
        observation.put("passed", true)
    }

    /** Freeze source-mapped rectangles on both sides of PixelCopy, never after PNG encoding. */
    private fun pptxPixelProbe(route: NativeReaderDocumentRoute, reader: ReaderModel, layout: PptxLayout,
        includePaper: Boolean = false): PptxPixelProbe {
        val pages = all(route.view).filterIsInstance<NativeReaderPages>().single { it.isShown }
        val geometry = requireNotNull(pages.pageGeometry(0)); check(geometry.rotation == 0)
        val page = requireNotNull(pages.layoutManager?.findViewByPosition(0))
        // Exact bound fixture XML: slide 10080625 x 5670550 EMU; title rectangle
        // (540000,720000)-(9180000,1800000), accent1=18A303. Interior below text.
        val point = geometry.itemAt(900000f / 10080625f, 1600000f / 5670550f * geometry.fullHeight)
        val pageBounds = bounds(page); val root = bounds(route.view)
        val window = Rect((pageBounds.left + point.x).toInt() - 1, (pageBounds.top + point.y).toInt() - 1,
            (pageBounds.left + point.x).toInt() + 2, (pageBounds.top + point.y).toInt() + 2)
        requireExposedPageRect(route, pages, window)
        val patch = Rect(window).apply { offset(-root.left, -root.top) }
        val paper = if (includePaper) {
            // Blank source between the title panel ending at 1,800,000 EMU and
            // the body panel starting at 2,160,000. At neither scale is this chrome.
            val blank = geometry.itemAt(900000f / 10080625f, 1970000f / 5670550f * geometry.fullHeight)
            val x = (pageBounds.left + blank.x).toInt(); val y = (pageBounds.top + blank.y).toInt()
            Rect(x - 1, y - 1, x + 2, y + 2).also { sample ->
                requireNotNull(clippedBounds(page)).let { check(it.contains(sample)) }
                requireExposedPageRect(route, pages, sample)
                sample.offset(-root.left, -root.top)
            }
        } else null
        return PptxPixelProbe(patch, pptxWordBounds(route, layout.current(reader)), reader.viewport.zoom, paper)
    }

    private fun pptxTitlePixels(bitmap: Bitmap, probe: PptxPixelProbe, expectedInk: Int, observation: JSONObject) {
        val patch = probe.fill
        val colors = (patch.top until patch.bottom).flatMap { y -> (patch.left until patch.right).map { x -> bitmap.getPixel(x, y) } }
        observation.put("expectedFillArgb", "ff18a303").put("fillPatchInCapture", patch.toShortString())
            .put("actualFillArgb", JSONArray(colors.map { Integer.toHexString(it) })).put("zoom", probe.zoom)
        val word = probe.word
        var ink = 0
        for (y in word.top until word.bottom) for (x in word.left until word.right)
            if (bitmap.getPixel(x, y) == expectedInk) ink++
        observation.put("expectedInkArgb", Integer.toHexString(expectedInk)).put("exactInkPixels", ink)
            .put("wordBoundsInCapture", word.toShortString())
        assertTrue("PPTX authored green fill must survive app dark/theme/zoom", colors.all { it == 0xff18a303.toInt() })
        assertTrue("Expected heading ink ${Integer.toHexString(expectedInk)} in captured word bounds", ink > 0)
        probe.paper?.let { paper ->
            val black = (paper.top until paper.bottom).sumOf { y ->
                (paper.left until paper.right).count { x -> bitmap.getPixel(x, y) == Color.BLACK }
            }
            observation.put("paperPatchInCapture", paper.toShortString()).put("exactBlackPaperPixels", black)
            assertEquals("The exposed, unpainted slide must use Adaptive Dark paper", 9, black)
        }
        observation.put("allNineFillPixelsExact", true).put("passed", true)
    }

    /** Real model geometry + real Normal-page gesture/copy; never installs synthetic selection. */
    private fun verifyNormalSelectionCopy(scenario: ActivityScenario<ReaderTestActivity>, reader: ReaderModel,
        route: NativeReaderDocumentRoute, epoch: Long, sourceHash: String, deadline: Long, receipt: JSONObject,
        pptxLayout: PptxLayout? = null, authoredRange: String? = null, useOwnedRangeClipboard: Boolean = false,
        expectedSource: Uri? = null) {
        val rangeCopy = authoredRange != null
        lateinit var pages: NativeReaderPages
        lateinit var clipboard: ClipboardManager
        var previous: ClipData? = null
        var clipboardDecor: View? = null
        val fb2Range = rangeCopy && !useOwnedRangeClipboard && receipt.getString("extension") == "fb2"
        var fb2: Fb2RangeClipboard? = null
        var wroteClipboard = false
        var ownedCopyText: String? = null
        var rangeSentinelTime: Long? = null
        var rangeResultTime: Long? = null
        var primaryFailure: Throwable? = null
        val sentinel = "alldoc-owned-selection-" + receipt.getString("nonce")
        val expectedCopy = authoredRange ?: "AllDoc"
        val scope = when {
            rangeCopy && pptxLayout != null -> "Normal fit; real touch range from slide title to body; exact clipboard"
            rangeCopy -> "Normal fit; real touch range across authored text blocks; exact clipboard"
            else -> "Normal route word copy; not selected-pixel or dark-zoom qualification"
        }
        val evidence = JSONObject().put("status", "pending").put("page", 0).put("expected", expectedCopy)
            .put("input", "owned NativeReaderPages touch dispatch; accessibility Copy selected text")
            .put("scope", scope)
        receipt.put("normalSelectionCopy", evidence)
        if (fb2Range) evidence.put("clipboardRestored", false)
        fun owner(activity: ReaderTestActivity) {
            activity.verifyTestDisplay()
            assertTrue(activity.window.decorView.hasWindowFocus())
            assertEquals(epoch, reader.documentId); assertEquals(sourceHash, reader.documentHash)
            expectedSource?.let { assertEquals("Copy must keep the originally opened URI", it, reader.source) }
            assertFalse(reader.textMode); assertFalse(reader.horizontalPages); assertFalse(reader.sheetMode)
            assertNull(reader.error)
            if (rangeCopy) {
                // The reading-page label follows the viewport's one-third probe. A short
                // authored page 0 can remain exposed while that label correctly names page 1.
                val target = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                assertEquals(0, pages.getChildAdapterPosition(target))
                assertSame(pages, target.parent)
                val exposed = requireNotNull(clippedBounds(target))
                assertTrue(exposed.intersect(requireNotNull(clippedBounds(pages))))
                assertTrue(exposed.intersect(requireNotNull(clippedBounds(route.view))))
                val chrome = all(route.view).filterIsInstance<NativeDocumentChrome>().single { it.isShown }
                exposed.top = maxOf(exposed.top, bounds(readerChromeBar(chrome, Gravity.TOP)).bottom)
                val dock = readerChromeBar(chrome, Gravity.BOTTOM)
                if (dock.isShown) exposed.bottom = minOf(exposed.bottom, bounds(dock).top)
                requireExposedPageRect(route, pages, exposed)
                assertEquals(1f, reader.viewport.zoom, 0f)
                evidence.put("readingPage", reader.page).put("targetPage", 0)
                    .put("targetExposedBoundsInWindow", exposed.toShortString())
            }
            assertTrue(pages.isAttachedToWindow && pages.isShown)
            assertSame(activity.window.decorView, pages.rootView)
            if (useOwnedRangeClipboard) {
                pptxLayout?.let { layout ->
                    layout.current(reader)
                    assertEquals(ReadingMode.ORIGINAL, reader.appearanceForControls.mode)
                    assertEquals("PPTX", reader.info?.format)
                    assertEquals("VISUAL_BEST_EFFORT", reader.info?.fidelity)
                }
                val raster = requireNotNull(reader.pageImages[0])
                assertSame(raster.bitmap, pages.displayedPageBitmap(0))
                assertEquals(reader.viewport, pages.displayedPagePose(0))
            }
        }
        try {
            scenario.onActivity { activity ->
                pages = all(route.view).filterIsInstance<NativeReaderPages>().single { it.isShown }
                owner(activity)
                assertTrue(requireNotNull(reader.info).supportsPageText)
                // Ask the model for genuine session geometry; this does not install a selection.
                if (pptxLayout == null) reader.requestPageText(0, epoch)
                if (!useOwnedRangeClipboard) {
                    clipboard = activity.getSystemService(ClipboardManager::class.java)
                    if (fb2Range) {
                        val decor = activity.window.decorView
                        fb2 = Fb2RangeClipboard(NativeTestRangeClipboard(
                            focusedWindowToken = { pages.windowToken?.takeIf { token ->
                                pages.isAttachedToWindow && pages.rootView === decor && activity.window.decorView === decor &&
                                    decor.windowToken == token && decor.hasWindowFocus()
                            } },
                            readClip = { clipboard.primaryClip }, hasClip = clipboard::hasPrimaryClip,
                            writeClip = { clip -> if (clip == null) clipboard.clearPrimaryClip() else clipboard.setPrimaryClip(clip) },
                        ), sentinel, expectedCopy)
                    }
                    previous = clipboard.primaryClip
                    if (rangeCopy) {
                        check(previous != null || !clipboard.hasPrimaryClip()) { "The original clipboard is unreadable" }
                        clipboardDecor = activity.window.decorView
                        fb2?.window?.checkFocused()
                    }
                    check(previous?.let { clip -> (0 until clip.itemCount).all {
                        clip.getItemAt(it).uri == null && clip.getItemAt(it).intent == null && clip.getItemAt(it).text != null
                    } } != false) { "A restorable plain-text clipboard is required" }
                }
            }
            await(scenario, deadline, "Real first-page text geometry must settle", observe = {
                evidence.put("pageTextAvailable", pptxLayout != null || reader.pageText[0] != null)
                    .put("pageGeometryAvailable", pages.pageGeometry(0) != null)
            }) {
                reader.documentId == epoch && (pptxLayout != null || reader.pageText[0] != null) &&
                    pages.pageGeometry(0) != null &&
                    completedVisiblePages(route.view, epoch, receipt) != null
            }
            var down = 0L
            var x = 0f; var y = 0f
            fun dispatch(action: Int) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
                try { assertTrue(pages.dispatchTouchEvent(event)) } finally { event.recycle() }
            }
            scenario.onActivity { activity ->
                owner(activity)
                assertNull("No preinstalled selection may satisfy this test", nativeTestAction(pages, "Copy selected text"))
                val text = pptxLayout?.current(reader) ?: requireNotNull(reader.pageText[0])
                val start = if (rangeCopy) normalRangeStart(text, expectedCopy) else text.text.indexOf("AllDoc")
                assertTrue(start >= 0)
                val boxes = text.selectionBoxes.filter { it.end > start && it.start < start + 6 }
                assertTrue("Use measured glyph boxes, never guessed coordinates", boxes.isNotEmpty())
                val geometry = requireNotNull(pages.pageGeometry(0))
                val page = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                val point = geometry.itemAt((boxes.minOf { it.left } + boxes.maxOf { it.right }) / 2f,
                    (boxes.minOf { it.top } + boxes.maxOf { it.bottom }) / 2f * geometry.fullHeight)
                x = page.left + point.x; y = page.top + point.y
                val viewport = bounds(pages)
                val hitX = viewport.left + x.toInt(); val hitY = viewport.top + y.toInt()
                assertTrue(requireNotNull(clippedBounds(pages)).contains(hitX, hitY))
                val chrome = all(route.view).filterIsInstance<NativeDocumentChrome>().single { it.isShown }
                assertTrue("Selection point must be below the real header", hitY >= bounds(readerChromeBar(chrome, Gravity.TOP)).bottom)
                val dock = readerChromeBar(chrome, Gravity.BOTTOM)
                if (dock.isShown) assertTrue("Selection point must be above the real dock", hitY < bounds(dock).top)
                evidence.put("wordStart", start).put("wordEnd", start + 6).put("measuredBoxes", boxes.size)
                    .put("touchX", x).put("touchY", y)
                check(deadline - SystemClock.uptimeMillis() > ViewConfiguration.getLongPressTimeout() + 100L)
                down = SystemClock.uptimeMillis(); dispatch(MotionEvent.ACTION_DOWN)
            }
            try {
                SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 100)
                if (rangeCopy) {
                    await(scenario, deadline, "Held first word must have an admitted selection", observe = {
                        val key = if (pptxLayout != null) "heldTitleSelected" else "heldStartSelected"
                        evidence.put(key, pages.hasActiveSelection(epoch))
                    }) { pages.hasActiveSelection(epoch) && nativeTestAction(pages, "Copy selected text") != null }
                }
                scenario.onActivity { activity ->
                    owner(activity)
                    if (rangeCopy) {
                        val layout = pptxLayout?.current(reader) ?: requireNotNull(reader.pageText[0])
                        if (pptxLayout != null) {
                            evidence.put("optionalCompleteLayoutAtMove", reader.pageText[0]?.complete == true)
                            assertTrue("Expected the authored title and next shape in slide reading order",
                                layout.text.startsWith("$PPTX_CROSS_SHAPE_COPY pages."))
                        }
                        val endOffset = normalRangeStart(layout, expectedCopy) + expectedCopy.length
                        val end = measuredRangeEnd(route, pages, layout, endOffset)
                        if (useOwnedRangeClipboard) assertTrue("The two authored blocks must occupy separate drawn lines", end.y > y)
                        x = end.x
                        y = end.y
                        evidence.put("endExclusive", endOffset).put("dragEndX", x).put("dragEndY", y)
                        dispatch(MotionEvent.ACTION_MOVE)
                    }
                    dispatch(MotionEvent.ACTION_UP)
                }
            } catch (failure: Throwable) {
                if (rangeCopy) try {
                    scenario.onActivity { activity ->
                        owner(activity)
                        val cancel = MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, x, y, 0)
                        try { pages.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
                    }
                } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
            await(scenario, deadline, "Long press must expose an actual selection copy action", observe = {
                evidence.put("copyActionAvailable", nativeTestAction(pages, "Copy selected text") != null)
            }) {
                reader.documentId == epoch && !reader.textMode && nativeTestAction(pages, "Copy selected text") != null
            }
            scenario.onActivity { activity ->
                owner(activity)
                fun finishCopy() {
                    assertTrue(requireNotNull(nativeTestAction(pages, "Clear text selection"))())
                    assertNull(nativeTestAction(pages, "Copy selected text"))
                    owner(activity)
                    evidence.put("copied", expectedCopy).put("textMode", reader.textMode)
                    if (!fb2Range) evidence.put("status", "passed")
                }
                if (useOwnedRangeClipboard) {
                    nativeTestCopyCrossElement(pages, expectedCopy,
                        onRestored = { evidence.put("clipboardRestored", true) },
                        onSentinelWritten = { evidence.put("clipboardWritten", true) },
                        onExactCopy = { evidence.put("exactCopyVerified", true) }) { owner(activity) }
                    finishCopy()
                    return@onActivity
                }
                fun writeSentinel() {
                    val clip = ClipData.newPlainText(sentinel, sentinel)
                    val custody = fb2
                    if (custody == null) clipboard.setPrimaryClip(clip) else custody.writeSentinel(clip, clipboard::setPrimaryClip)
                    wroteClipboard = true
                }
                if (rangeCopy) {
                    val action = requireNotNull(nativeTestAction(pages, "Copy selected text"))
                    val before = previous
                    fb2?.window?.checkFocused()
                    val current = clipboard.primaryClip
                    val unchanged = if (before == null || current == null) before === current && !clipboard.hasPrimaryClip() else
                        before.itemCount == current.itemCount &&
                            before.description.timestamp == current.description.timestamp &&
                            before.description.label?.toString() == current.description.label?.toString() &&
                            before.description.mimeTypeCount == current.description.mimeTypeCount &&
                            (0 until current.description.mimeTypeCount).all {
                                before.description.getMimeType(it) == current.description.getMimeType(it)
                            } &&
                            (0 until current.itemCount).all { index ->
                                val item = current.getItemAt(index)
                                item.uri == null && item.intent == null &&
                                    item.htmlText == before.getItemAt(index).htmlText &&
                                    item.text?.toString() == before.getItemAt(index).text?.toString()
                            }
                    assertTrue("Clipboard changed before the range test's first write", unchanged)
                    writeSentinel()
                    fb2?.window?.checkFocused()
                    val marker = requireNotNull(clipboard.primaryClip)
                    val ownedSentinel = fb2?.sentinel?.observe(marker) != false
                    check(ownedSentinel && matchesClip(marker, sentinel, sentinel)) { "Clipboard changed before Copy" }
                    val writtenAt = marker.description.timestamp
                    rangeSentinelTime = writtenAt
                    val copied = fb2?.copy { mark -> pages.withSelectionCopyMarkerForTest(mark, action) } ?: action()
                    fb2?.window?.checkFocused()
                    val result = clipboard.primaryClip
                    val ownedResult = fb2?.result?.observe(result) != false
                    val timestamp = result?.description?.timestamp
                    if (copied && ownedResult && timestamp != null && timestamp >= writtenAt &&
                        matchesClip(result, "Document text", expectedCopy)) rangeResultTime = timestamp
                    if (rangeResultTime == null && pptxLayout != null) {
                        evidence.put("copyReadback", nativeTestRangeCopyReadback(copied, result, sentinel,
                            writtenAt, expectedCopy, pptxLayout.text.text))
                    }
                    assertTrue("Copy must produce the exact authored range in a new plain-text clip",
                        rangeResultTime != null)
                } else {
                    writeSentinel()
                    val action = requireNotNull(nativeTestAction(pages, "Copy selected text"))
                    val actionSucceeded = try { action() } finally {
                        // Record the synchronous production write even if the exact word oracle fails.
                        val result = clipboard.primaryClip
                        val item = result?.takeIf { it.itemCount == 1 }?.getItemAt(0)
                        if (result?.description?.label?.toString() == "Document text" &&
                            item?.uri == null && item?.intent == null) ownedCopyText = item?.text?.toString()
                    }
                    assertTrue(actionSucceeded)
                    val copied = clipboard.primaryClip
                    assertEquals(1, copied?.itemCount)
                    assertEquals(expectedCopy, copied?.getItemAt(0)?.text?.toString())
                }
                finishCopy()
            }
        } catch (failure: Throwable) {
            primaryFailure = failure
            evidence.put("status", "failed").put("failure", failure.toString())
            throw failure
        } finally {
            if (wroteClipboard || fb2?.sentinel?.attempted == true) try {
                scenario.onActivity { activity ->
                    fb2?.let { custody ->
                        custody.restore(previous, {
                            activity.verifyTestDisplay()
                            check(activity.window.decorView === clipboardDecor) { "FB2 clipboard window changed" }
                        }, { evidence.put("clipboardRestored", true) })
                        if (primaryFailure == null) evidence.put("status", "passed")
                        return@onActivity
                    }
                    if (rangeCopy) {
                        activity.verifyTestDisplay()
                        val decor = activity.window.decorView
                        check(decor === clipboardDecor && decor.isAttachedToWindow && decor.hasWindowFocus()) {
                            "Restore the clipboard only from the same focused fixture window"
                        }
                    } else owner(activity)
                    val current = clipboard.primaryClip
                    val ours = if (rangeCopy) {
                        val timestamp = current?.description?.timestamp
                        val ownSentinel = rangeSentinelTime != null && timestamp == rangeSentinelTime &&
                            matchesClip(current, sentinel, sentinel)
                        val ownResult = rangeResultTime != null && timestamp == rangeResultTime &&
                            matchesClip(current, "Document text", expectedCopy)
                        ownSentinel || ownResult
                    } else {
                        val item = current?.takeIf { it.itemCount == 1 }?.getItemAt(0)
                        val label = current?.description?.label?.toString()
                        item?.uri == null && item?.intent == null &&
                            (label == sentinel && item?.text?.toString() == sentinel ||
                                ownedCopyText != null && label == "Document text" && item?.text?.toString() == ownedCopyText)
                    }
                    evidence.put("clipboardRestored", false)
                    check(ours) { "Clipboard ownership changed; preserve it instead of overwriting another owner" }
                    previous?.let(clipboard::setPrimaryClip) ?: clipboard.clearPrimaryClip()
                    evidence.put("clipboardRestored", true)
                }
            } catch (cleanup: Throwable) {
                evidence.put("clipboardRestoreError", cleanup.toString())
                val original = primaryFailure
                if (original == null) {
                    if (fb2Range) evidence.put("status", "failed").put("failure", cleanup.toString())
                    throw cleanup
                }
                if (original !== cleanup) original.addSuppressed(cleanup)
            }
        }
    }

    private fun normalRangeStart(text: PageText, expected: String): Int {
        val start = text.text.indexOf(expected)
        assertTrue("The live page must expose one exact authored range",
            start >= 0 && start == text.text.lastIndexOf(expected))
        return start
    }

    private fun measuredRangeEnd(route: NativeReaderDocumentRoute, pages: NativeReaderPages,
        text: PageText, end: Int): android.graphics.PointF {
        val glyph = requireNotNull(text.glyphs.singleOrNull { it.start == end - 1 && it.end == end }) {
            "Measured trailing glyph of the authored range is missing"
        }
        assertFalse("The authored range ends on a left-to-right glyph", glyph.resolvedRtl == true)
        val geometry = requireNotNull(pages.pageGeometry(0))
        val page = requireNotNull(pages.layoutManager?.findViewByPosition(0))
        val point = geometry.itemAt(glyph.left + (glyph.right - glyph.left) * .9f,
            (glyph.top + glyph.bottom) / 2f * geometry.fullHeight)
        point.offset(page.left.toFloat(), page.top.toFloat())
        val viewport = bounds(pages)
        val hitX = viewport.left + point.x.toInt()
        val hitY = viewport.top + point.y.toInt()
        requireExposedPageRect(route, pages, Rect(hitX, hitY, hitX + 1, hitY + 1))
        return point
    }

    private fun all(root: View): List<View> = buildList {
        fun visit(view: View, depth: Int) {
            check(depth <= 64 && size < 4096) { "Owned reader tree exceeded fixture bound" }
            add(view)
            if (view is ViewGroup) repeat(view.childCount) { visit(view.getChildAt(it), depth + 1) }
        }
        visit(root, 0)
    }

    private fun bounds(view: View): Rect {
        val at = IntArray(2)
        view.getLocationInWindow(at)
        return Rect(at[0], at[1], at[0] + view.width, at[1] + view.height)
    }

    // getLocalVisibleRect includes ancestor clipping; convert every rectangle to window coordinates.
    private fun clippedBounds(view: View): Rect? {
        if (!view.isShown || !view.isAttachedToWindow) return null
        val clipped = Rect()
        if (!view.getLocalVisibleRect(clipped) || clipped.isEmpty) return null
        val origin = bounds(view)
        clipped.offset(origin.left, origin.top)
        return clipped
    }

    private data class TexFormulaFrame(val row: NativeMarkdownDiagramRow, val raster: Bitmap,
        val generation: Int, val area: Rect, val paper: Int)

    private fun texFormulaFrames(root: View, body: Rect, receipt: JSONObject): List<TexFormulaFrame>? {
        val text = all(root).filterIsInstance<NativeReaderTextView>().singleOrNull { it.isShown }
            ?: return null
        if (!text.hasWindowFocus() || text.isLayoutRequested || root.isLayoutRequested) return null
        val rows = all(text).filterIsInstance<NativeMarkdownDiagramRow>()
            .filter { it.parent === text && it.isAttachedToWindow && it.isShown }
            .sortedBy(text::getChildAdapterPosition)
        val checks = JSONArray()
        receipt.put("texFormulaRows", checks)
        val origin = bounds(root)
        val frames = rows.map { row ->
            val position = text.getChildAdapterPosition(row)
            val check = JSONObject().put("adapterPosition", position).put("state", "pending")
            checks.put(check)
            if (row.geometrySettled && all(row).filterIsInstance<TextView>().any {
                    it.isShown && it.text.toString() == "Math could not be rendered."
                }) {
                check.put("state", "render_failed")
                throw AssertionError("TeX formula row $position reported a render failure")
            }
            if (!row.showsImage) {
                check.put("state", "source_visible")
                throw AssertionError("TeX formula row $position is showing source")
            }
            if (position < 0 || row.isLayoutRequested || text.hasPendingAdapterUpdates() ||
                !row.completedPresentationBounds(Rect())) return@map null
            val image = row.selectionImage
            val raster = (image.drawable as? BitmapDrawable)?.bitmap?.takeUnless { it.isRecycled }
                ?: return@map null
            if (image.documentOwner == null) return@map null
            val clipped = clippedBounds(image) ?: return@map null
            val destination = image.labelViewport() ?: return@map null
            val imageBounds = bounds(image)
            destination.offset(imageBounds.left.toFloat(), imageBounds.top.toFloat())
            val area = Rect(kotlin.math.ceil(destination.left).toInt(), kotlin.math.ceil(destination.top).toInt(),
                kotlin.math.floor(destination.right).toInt(), kotlin.math.floor(destination.bottom).toInt())
            if (area.width() <= 4 || area.height() <= 4 || !clipped.contains(area)) return@map null
            area.offset(-origin.left, -origin.top)
            if (!body.contains(area)) return@map null
            val paper = (image.background as? ColorDrawable)?.color ?: return@map null
            check.put("state", "rendered").put("boundsInCapture", area.toShortString())
            TexFormulaFrame(row, raster, raster.generationId, area, paper)
        }
        return frames.filterNotNull().takeIf { rows.size == 2 && it.size == 2 }
    }

    private fun awaitTexFrameCommit(scenario: ActivityScenario<ReaderTestActivity>, root: View,
        deadline: Long, checkFrame: () -> Unit) {
        if (Build.VERSION.SDK_INT < 29) return
        val ready = CountDownLatch(1)
        val callback = Runnable { ready.countDown() }
        lateinit var observer: ViewTreeObserver
        scenario.onActivity { activity ->
            activity.verifyTestDisplay()
            assertSame(activity.window.decorView, root.rootView)
            assertTrue(root.hasWindowFocus() && root.isHardwareAccelerated)
            checkFrame()
            observer = root.viewTreeObserver
            observer.registerFrameCommitCallback(callback)
            root.postInvalidateOnAnimation()
        }
        try {
            assertTrue("No committed TeX formula frame before the evidence deadline",
                ready.await((deadline - SystemClock.uptimeMillis()).coerceAtLeast(0), TimeUnit.MILLISECONDS))
        } finally {
            scenario.onActivity { if (observer.isAlive) observer.unregisterFrameCommitCallback(callback) }
        }
    }

    private fun assertTexFormulaPixels(bitmap: Bitmap, frames: List<TexFormulaFrame>, receipt: JSONObject) {
        val evidence = JSONArray()
        receipt.put("texFormulaPixels", evidence)
        frames.forEachIndexed { index, frame ->
            assertTrue(Rect(0, 0, bitmap.width, bitmap.height).contains(frame.area))
            val interior = Rect(frame.area).apply { inset(2, 2) }
            var ink = 0
            var paper = 0
            for (y in interior.top until interior.bottom) for (x in interior.left until interior.right) {
                val pixel = bitmap.getPixel(x, y)
                val distance = maxOf(kotlin.math.abs(Color.red(pixel) - Color.red(frame.paper)),
                    kotlin.math.abs(Color.green(pixel) - Color.green(frame.paper)),
                    kotlin.math.abs(Color.blue(pixel) - Color.blue(frame.paper)))
                if (distance >= 48) ink++
                if (distance <= 8) paper++
            }
            evidence.put(JSONObject().put("formula", index + 1).put("boundsInCapture", frame.area.toShortString())
                .put("interiorInkPixels", ink).put("interiorPaperPixels", paper))
            assertTrue("No distinct formula ink in the captured image of TeX row ${index + 1}", ink >= 8 && paper >= 8)
        }
    }

    private fun completedVisiblePages(root: View, epoch: Long, receipt: JSONObject): JSONObject? {
        val check = JSONObject().put("requestedEpoch", epoch).put("root", viewState(root))
            .put("allExposedDrawsCompleted", false)
        receipt.put("lastVisiblePageCheck", check)
        fun unavailable(reason: String): JSONObject? {
            check.put("unavailableReason", reason)
            if (!receipt.has("firstPendingVisiblePageCheck")) receipt.put("firstPendingVisiblePageCheck", check)
            return null
        }
        val candidates = all(root).filterIsInstance<NativeReaderPages>()
        check.put("mountedPageSurfaces", JSONArray(candidates.map { viewState(it) }))
        val pages = candidates.firstOrNull { it.isShown } ?: return unavailable("no_shown_mounted_pages")
        // Dump before clipping: hidden/empty viewport must not erase the existing raw draw evidence.
        val text = StringWriter().also { pages.dumpPageFrame("", PrintWriter(it)) }.toString()
        if (text.startsWith("alldocPageFrame=")) check.put("rawPageFrame", JSONObject(text.substringAfter("alldocPageFrame=")))
        val viewport = clippedBounds(pages) ?: return unavailable("pages_not_attached_or_not_locally_visible")
        val rootClip = clippedBounds(root) ?: return unavailable("root_not_attached_or_not_locally_visible")
        if (!viewport.intersect(rootClip)) return unavailable("page_root_intersection_empty")
        // Conservatively include the full clipped reader viewport, even portions overlaid by
        // floating chrome. This includes visible strips beside the rounded dock; a full-width
        // footer-band subtraction could incorrectly omit an actually visible page sliver.
        if (viewport.isEmpty) return unavailable("empty_viewport")
        // Use live child bounds, including children with no completed draw. Draw diagnostics cannot
        // supply the visibility of a still-loading page. RecyclerView's adapter positions map to page indexes.
        val children = (0 until pages.childCount).mapNotNull { index ->
            val child = pages.getChildAt(index)
            clippedBounds(child)?.let { pages.getChildAdapterPosition(child) to it }
        }
        val visible = readerExposedPageIndexes(viewport, children)
        if (!text.startsWith("alldocPageFrame=")) return unavailable("debug_page_frame_unavailable")
        val frame = JSONObject(text.substringAfter("alldocPageFrame="))
            .put("visibilityPolicy", "live_children_intersect_clipped_reader_viewport_including_chrome_overlays")
            .put("exposedPageIndexes", JSONArray(visible))
            .put("exposedViewportInWindow", viewport.toShortString())
            .put("exposedPageBoundsInWindow", JSONArray(children.filter { it.first in visible }.sortedBy { it.first }
                .map { (page, rect) -> JSONObject().put("page", page).put("bounds", rect.toShortString()) }))
        val ready = readerVisibleDrawsCompleted(frame, epoch, visible)
        frame.put("allExposedDrawsCompleted", ready)
        if (!ready && !receipt.has("firstPendingVisiblePageCheck")) receipt.put("firstPendingVisiblePageCheck", frame)
        receipt.put("lastVisiblePageCheck", frame) // Retain pending/loading evidence on timeout too.
        return frame.takeIf { ready }
    }

    private fun viewState(view: View): JSONObject = JSONObject().put("type", view.javaClass.simpleName)
        .put("shown", view.isShown).put("attached", view.isAttachedToWindow).put("visibility", view.visibility)
        .put("width", view.width).put("height", view.height).put("boundsInWindow", bounds(view).toShortString())
        .put("clippedBoundsInWindow", clippedBounds(view)?.toShortString() ?: JSONObject.NULL)
        .put("layoutRequested", view.isLayoutRequested).put("windowFocus", view.hasWindowFocus())

    private fun observeReadiness(stage: String, reader: ReaderModel, route: NativeReaderDocumentRoute?,
        width: Int, sourceHash: String, appearance: AppAppearance, settings: ThemeSettings, receipt: JSONObject) {
        val root = route?.view
        // Evaluate independently of the admission predicate; none of these probes starts rendering or changes ownership.
        val diagnostic = JSONObject()
        try { diagnostic.put("renderDemand", readerRenderDemandSnapshot(reader)) }
        catch (error: Exception) { diagnostic.put("renderDemandError", error.toString()) }
        try {
            val raw = StringWriter().also { route?.dumpPageFrame("", PrintWriter(it)) }.toString()
            raw.lineSequence().filter { it.startsWith("alldocPageRoute=") || it.startsWith("alldocPageFrame=") }.forEach {
                diagnostic.put(it.substringBefore('='), JSONObject(it.substringAfter('=')))
            }
        } catch (error: Exception) { diagnostic.put("rawDumpError", error.toString()) }
        val visible = try {
            root?.let { completedVisiblePages(it, reader.documentId, receipt) }
        } catch (error: Exception) {
            diagnostic.put("visibleProbeError", error.toString()); null
        }
        if (root == null) receipt.put("lastVisiblePageCheck", JSONObject().put("unavailableReason", "route_unavailable")
            .put("allExposedDrawsCompleted", false))
        val branch = when { reader.sheetMode -> "sheet"; reader.info?.continuous == true || reader.textMode -> "text"; else -> "pages" }
        val gates = JSONObject().put("noError", reader.error == null).put("sourceHashMatches", reader.documentHash == sourceHash)
            .put("infoPresent", reader.info != null).put("notLoading", !reader.loading)
            .put("notPageLoading", !reader.pageLoading).put("notTextLoading", !reader.textLoading)
            .put("notSheetsLoading", !reader.sheetsLoading).put("noSheetsError", reader.sheetsError == null)
            .put("bitmapPresent", reader.bitmap != null).put("textPresent", reader.text != null)
            .put("sheetFramePresent", reader.sheetFrame != null).put("allVisiblePagesReady", visible != null)
            .put("selectedBranchContentReady", when (branch) {
                "sheet" -> reader.sheetFrame != null; "text" -> reader.text != null
                else -> reader.bitmap != null && visible != null
            })
            .put("appAppearanceMatches", reader.appAppearance == appearance)
            .put("documentAppearanceMatches", reader.appearanceForControls == settings)
            .put("rootShown", root?.isShown == true).put("rootWidthMatches", root?.width == width)
            .put("rootHeightPositive", (root?.height ?: 0) > 0)
            .put("hostWidthPositive", ((root?.parent as? View)?.width ?: 0) > 0)
        val state = JSONObject().put("stage", stage).put("uptimeMs", SystemClock.uptimeMillis())
            .put("gates", gates).put("gateScope", "individual_observations_not_all_required_for_every_branch")
            .put("selectedBranch", branch).put("expectedWidth", width).put("documentEpoch", reader.documentId)
            .put("documentHash", reader.documentHash ?: JSONObject.NULL).put("readerVisible", reader.readerVisible)
            .put("page", reader.page).put("pageCount", reader.info?.pageCount ?: JSONObject.NULL)
            .put("pageImageKeys", JSONArray(reader.pageImages.keys.sorted())).put("failedPages", JSONArray(reader.failedPages.sorted()))
            .put("error", reader.error ?: JSONObject.NULL).put("sheetsError", reader.sheetsError ?: JSONObject.NULL)
            .put("settings", reader.settings.toString()).put("effectiveSettings", reader.effectiveSettings.toString())
            .put("appAppearance", reader.appAppearance.toString())
            .put("mountedRoot", root?.let(::viewState) ?: JSONObject.NULL)
            .put("mountedHost", (root?.parent as? View)?.let(::viewState) ?: JSONObject.NULL)
            .put("routeAndPageFrame", diagnostic)
            .put("visiblePageCheck", receipt.optJSONObject("lastVisiblePageCheck") ?: JSONObject.NULL)
        val phases = receipt.optJSONObject("readinessWaits") ?: JSONObject().also { receipt.put("readinessWaits", it) }
        val history = phases.optJSONObject(stage) ?: JSONObject().put("first", state).put("polls", 0).also { phases.put(stage, it) }
        history.put("last", state).put("polls", history.getInt("polls") + 1) // Bounded first/last, not an unbounded poll log.
    }

    private fun sourceState(source: File, expected: String): JSONObject {
        val state = JSONObject().put("name", source.name).put("expectedSha256", expected).put("matchesExpected", false)
        try {
            if (!source.isFile) return state.put("status", "missing")
            val bytes = source.readBytes()
            val actual = sha(bytes)
            state.put("status", "read").put("bytes", bytes.size).put("sha256", actual).put("matchesExpected", actual == expected)
        } catch (error: Exception) { state.put("status", "read_failed").put("error", error.toString()) }
        return state
    }

    private fun await(scenario: ActivityScenario<ReaderTestActivity>, deadline: Long, message: String,
        observe: () -> Unit, condition: () -> Boolean) {
        while (SystemClock.uptimeMillis() < deadline) {
            var done = false
            scenario.onActivity { observe(); it.verifyTestDisplay(); done = condition() }
            if (done) return
            SystemClock.sleep(25)
        }
        scenario.onActivity { observe() }
        throw AssertionError(message)
    }

    private fun capture(scenario: ActivityScenario<ReaderTestActivity>, view: View, readyDeadline: Long? = null,
        ready: () -> Boolean = { true }, checkFrame: () -> Unit): Bitmap {
        fun waitMillis() = minOf(2_000L, readyDeadline?.let { (it - SystemClock.uptimeMillis()).coerceAtLeast(0) } ?: 2_000L)
        fun withinDeadline() = readyDeadline == null || SystemClock.uptimeMillis() < readyDeadline
        val frames = CountDownLatch(1)
        scenario.onActivity { view.postOnAnimation { view.postOnAnimation { frames.countDown() } } }
        assertTrue("Reader did not present frames", frames.await(waitMillis(), TimeUnit.MILLISECONDS))
        val status = CompletableFuture<Int>()
        lateinit var bitmap: Bitmap
        var requested = false
        fun request(activity: ReaderTestActivity) {
            activity.verifyTestDisplay()
            if (!withinDeadline() || !ready()) return
            checkFrame()
            if (!withinDeadline()) return
            val rect = bounds(view)
            bitmap = Bitmap.createBitmap(rect.width(), rect.height(), Bitmap.Config.ARGB_8888)
            if (!withinDeadline()) { bitmap.recycle(); return }
            try {
                PixelCopy.request(activity.window, rect, bitmap, { status.complete(it) }, Handler(Looper.getMainLooper()))
                requested = true
            } catch (failure: Throwable) { bitmap.recycle(); throw failure }
        }
        if (readyDeadline == null) scenario.onActivity { request(it) }
        else {
            while (!requested && withinDeadline()) {
                scenario.onActivity { request(it) }
                if (!requested) SystemClock.sleep(minOf(25L, waitMillis()))
            }
        }
        assertTrue("No current completed frame at PixelCopy admission", requested)
        try {
            val result: Int = try { status.get(waitMillis(), TimeUnit.MILLISECONDS) }
            catch (timeout: TimeoutException) { throw AssertionError("PixelCopy timed out", timeout) }
            assertEquals(PixelCopy.SUCCESS, result)
            scenario.onActivity {
                assertTrue("PixelCopy outlived the capture deadline", withinDeadline())
                checkFrame()
            }
            return bitmap
        } catch (failure: Throwable) {
            // A timed-out request still owns the destination until its terminal callback.
            status.whenComplete { _, _ -> bitmap.recycle() }
            throw failure
        }
    }

    private fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
}

private fun matchesClip(clip: ClipData?, label: String, text: String): Boolean {
    if (clip == null || clip.itemCount != 1) return false
    val item = clip.getItemAt(0)
    return clip.description.label?.toString() == label &&
        clip.description.mimeTypeCount == 1 && clip.description.getMimeType(0) == "text/plain" &&
        item.uri == null && item.intent == null && item.htmlText == null && item.text?.toString() == text
}

/** Each marker is armed before its Android call. A returned readback also pins that write's timestamp. */
internal class Fb2RangeClipboard(val window: NativeTestRangeClipboard, sentinelLabel: String, expectedCopy: String) {
    val sentinel = Write(sentinelLabel, sentinelLabel)
    val result = Write("Document text", expectedCopy)

    fun writeSentinel(clip: ClipData, write: (ClipData) -> Unit) {
        window.checkFocused()
        sentinel.attempt { mark ->
            clip.description.extras = PersistableBundle().apply { putString(NATIVE_READER_COPY_TEST_MARKER, mark) }
            write(clip)
        }
    }

    fun copy(action: (String) -> Boolean): Boolean {
        window.checkFocused()
        return result.attempt(action)
    }

    class Write(private val label: String, private val text: String) {
        private var marker: String? = null
        private var timestamp: Long? = null
        val attempted get() = marker != null

        fun <T> attempt(action: (String) -> T): T {
            check(!attempted)
            val fresh = java.util.UUID.randomUUID().toString()
            marker = fresh
            return action(fresh)
        }

        fun marked(clip: ClipData?): Boolean = attempted &&
            clip?.description?.extras?.getString(NATIVE_READER_COPY_TEST_MARKER) == marker

        fun observe(clip: ClipData?): Boolean {
            if (clip == null || !marked(clip)) return false
            timestamp = clip.description.timestamp
            return true
        }

        fun owns(clip: ClipData): Boolean = marked(clip) && matchesClip(clip, label, text) &&
            (timestamp == null || timestamp == clip.description.timestamp)
    }

    fun restore(previous: ClipData?, assertOwner: () -> Unit, onRestored: () -> Unit) {
        // The caller records a cleanup error before suppressing it on any primary failure.
        window.restore(previous, { sentinel.owns(it) || result.owns(it) }, { sentinel.marked(it) || result.marked(it) },
            assertOwner, onRestored, primaryFailure = null)
    }
}
