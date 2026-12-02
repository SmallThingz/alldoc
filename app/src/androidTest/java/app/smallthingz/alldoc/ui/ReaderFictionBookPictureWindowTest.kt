package app.smallthingz.alldoc.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.PersistableBundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.MainActivity
import app.smallthingz.alldoc.state.ViewportState
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Shared real MainActivity/committed-window/visible-Copy checks for reflow pictures. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 30)
class ReaderFictionBookPictureWindowTest {
    @get:Rule val persistence = ReaderActivityPersistenceRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val original = ThemeSettings(ReadingMode.ORIGINAL, paper = false, tint = false)
    private val dark = ThemeSettings(ReadingMode.ADAPTIVE, paper = false, tint = false)
    private val text = "Before😀\nAfter coastal picture"
    private lateinit var report: JSONObject
    private lateinit var directory: File
    private var anchors = emptyList<Anchor>()
    private data class Anchor(val name: String, val x: Float, val y: Float, val color: Int?)
    private data class Stamp(val epoch: Long, val image: Bitmap, val generation: Int,
        val detail: Bitmap?, val detailGeneration: Int?, val pose: ViewportState,
        val bounds: Rect, val points: List<Pair<Int, Int>>, val geometry: List<Float>, val selected: Boolean)

    @Test fun ordinaryFictionBookImageKeepsAuthoredColorsAfterDarkZoomAndVisibleCopy() =
        verifyPictureWindow(epub = false)

    @Test fun ordinaryEpubImageKeepsAuthoredColorsAfterDarkZoomAndVisibleCopy() =
        verifyPictureWindow(epub = true)

    private fun verifyPictureWindow(epub: Boolean) {
        val extension = if (epub) "epub" else "fb2"
        val selector = if (epub) "ordinaryEpubImageKeepsAuthoredColorsAfterDarkZoomAndVisibleCopy"
            else "ordinaryFictionBookImageKeepsAuthoredColorsAfterDarkZoomAndVisibleCopy"
        val expectedText = if (epub) "Chapter 1\n$text" else text
        val copyWords = if (epub) listOf("Before", "After") else listOf("After")
        val nonce = requireNotNull(InstrumentationRegistry.getArguments().getString("alldocEvidenceNonce"))
        require(nonce.matches(Regex("[a-f0-9]{32}")))
        OrdinaryMainActivityScope.checkAdmission()
        directory = File(instrumentation.targetContext.cacheDir, "$extension-picture-window-$nonce")
        check(directory.mkdir())
        report = JSONObject().put("schema", 1).put("nonce", nonce).put("status", "incomplete")
            .put("selector", "ReaderFictionBookPictureWindowTest#$selector")
            .put("captures", JSONArray()).put("copiedText", JSONObject.NULL)
            .put("zoomDriver", "ReaderModel.updateViewport").put("embeddedFormat", "PNG")
            .put("documentFormat", extension).put("expectedText", expectedText).put("copiedWords", JSONArray())
        var failure: Throwable? = null
        try {
            persistence.runOrdinaryFullscreen { scenario ->
                val file = File(persistence.context.cacheDir, "authored-picture-$nonce.$extension")
                check(file.createNewFile())
                file.writeBytes(if (epub) epubFixture() else fixture())
                val before = file.readBytes()
                report.put("sourceSha256", sha(before)).put("sourceBytes", before.size)
                // Keep exact procedural fixture with evidence; the private source remains worker-owned.
                val keeper = File(directory, "fixture.$extension")
                check(keeper.createNewFile()); keeper.writeBytes(before)
                var bodyFailure: Throwable? = null
                try {
                    scenario.onActivity { model(it).open(Uri.fromFile(file), mimeHint = if (epub) "application/epub+zip" else "application/x-fictionbook+xml") }
                    await(scenario, "$extension admission") { model(it).let { m ->
                        !m.loading && m.documentHash == sha(before) && m.info?.pageCount == 1 && m.info?.supportsPageText == true
                    } }
                    scenario.onActivity { model(it).apply {
                        setAppearance(original); choosePageView(false); updateViewport(ViewportState())
                    } }
                    await(scenario, "Original publication") { stamp(it, file, original, 1f) != null }
                    scenario.onActivity { activity ->
                        anchors = locateOriginal(requireNotNull(model(activity).pageImages[0]).bitmap)
                    }
                    capture(scenario, file, original, 1f, "original-fit")
                    scenario.onActivity { model(it).setAppearance(dark) }
                    capture(scenario, file, dark, 1f, "dark-fit")
                    scenario.onActivity { model(it).updateViewport(ViewportState(zoom = 1.5f, centerX = 1f / 3f)) }
                    capture(scenario, file, dark, 1.5f, "dark-zoom")
                    for (word in copyWords) {
                        selectWord(scenario, file, expectedText, word)
                        // Keep the selected window before each real visible-toolbar Copy assertion.
                        val phase = if (epub) "selected-before-copy-${word.lowercase()}" else "selected-before-copy"
                        capture(scenario, file, dark, 1.5f, phase, checkPaint = false)
                        scenario.onActivity { activity ->
                            copyVisible(pages(activity), activity.window.decorView, word) {
                                OrdinaryMainActivityScope.verify(activity)
                                requireNotNull(stamp(activity, file, dark, 1.5f))
                            }
                            assertTrue(requireNotNull(nativeTestAction(pages(activity), "Clear text selection"))())
                        }
                    }
                    capture(scenario, file, dark, 1.5f, "dark-zoom-after-copy")
                    scenario.onActivity { model(it).updateViewport(ViewportState()) }
                    capture(scenario, file, dark, 1f, "dark-fit-return")
                } catch (caught: Throwable) { bodyFailure = caught; throw caught }
                finally {
                    try {
                        assertArrayEquals("$extension source must remain byte-exact", before, file.readBytes())
                        assertArrayEquals(before, keeper.readBytes())
                        report.put("fixtureBytesPreserved", true)
                        // Rule closes reader workers before retiring the private fixture directory.
                    } catch (cleanup: Throwable) { bodyFailure?.addSuppressed(cleanup) ?: throw cleanup }
                }
            }
            assertEquals(5 + copyWords.size, report.getJSONArray("captures").length())
            assertEquals(copyWords, (0 until report.getJSONArray("copiedWords").length()).map {
                report.getJSONArray("copiedWords").getString(it)
            })
            report.put("status", "pass")
        } catch (caught: Throwable) {
            failure = caught; report.put("failure", "${caught.javaClass.name}: ${caught.message}"); throw caught
        } finally {
            try {
                val output = File(directory, "receipt.json")
                check(output.createNewFile()); output.writeText(report.toString(2))
                instrumentation.addResults(Bundle().apply {
                    putString("alldoc.$extension.picture.captures", "cache/${directory.name}")
                    putString("alldoc.$extension.picture.receipt", "cache/${directory.name}/receipt.json")
                })
            } catch (cleanup: Throwable) { failure?.addSuppressed(cleanup) ?: throw cleanup }
        }
    }

    private fun picturePng(): ByteArray {
        val image = Bitmap.createBitmap(240, 96, Bitmap.Config.ARGB_8888)
        val encoded = try {
            for (y in 0 until image.height) for (x in 0 until image.width) image.setPixel(x, y,
                if (y < 48) { if (x < 120) Color.MAGENTA else Color.WHITE }
                else { if (x < 120) Color.BLACK else Color.GREEN })
            ByteArrayOutputStream().also { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }.toByteArray()
        } finally { image.recycle() }
        report.put("embeddedPngSha256", sha(encoded))
        return encoded
    }

    private fun fixture(): ByteArray {
        val encoded = picturePng()
        return ("<FictionBook xmlns:l='http://www.w3.org/1999/xlink'><body><section>" +
            "<p>Before😀</p><image l:href='#photo'/><p>After coastal picture</p></section></body>" +
            "<binary id='photo' content-type='image/png'>${Base64.getEncoder().encodeToString(encoded)}</binary></FictionBook>").toByteArray(Charsets.UTF_8)
    }
    /** Reuse the existing EPUB package; only the chapter and authored picture are replaced. */
    private fun epubFixture(): ByteArray {
        val asset = "reflow-picture/office-guide.epub"
        val template = instrumentation.context.assets.open(asset).use { it.readBytes() }
        assertEquals("Existing EPUB fixture changed", "9647e99b4c117d8eba5b8256ced2df9367e0390c37f82dc5d61d4b09243bf424", sha(template))
        report.put("templateAsset", asset).put("templateSha256", sha(template))
        val entries = linkedMapOf<String, ByteArray>()
        ZipInputStream(template.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                check(!entry.isDirectory && !entries.containsKey(entry.name))
                entries[entry.name] = zip.readBytes()
                zip.closeEntry()
            }
        }
        assertEquals(setOf("mimetype", "META-INF/container.xml", "EPUB/book.opf", "EPUB/nav.xhtml",
            "EPUB/chapter.xhtml", "EPUB/adaptive-fixture.png"), entries.keys)
        entries["EPUB/adaptive-fixture.png"] = picturePng()
        entries["EPUB/chapter.xhtml"] = ("<html xmlns='http://www.w3.org/1999/xhtml'><head><title>AllDoc field guide</title></head>" +
            "<body><p>Before😀</p><p><img src='adaptive-fixture.png' width='240' height='96' alt=''/></p>" +
            "<p>After coastal picture</p></body></html>").toByteArray(Charsets.UTF_8)
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            for ((name, bytes) in entries) {
                val entry = ZipEntry(name).apply {
                    time = 1_577_836_800_000L // DOS-era timestamp: no extended extra on mimetype.
                    if (name == "mimetype") {
                        method = ZipEntry.STORED
                        size = bytes.size.toLong()
                        crc = CRC32().apply { update(bytes) }.value
                    }
                }
                zip.putNextEntry(entry); zip.write(bytes); zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
    private fun model(activity: MainActivity) = ViewModelProvider(activity)[ReaderModel::class.java]
    private fun pages(activity: MainActivity) = nativeTestViews(activity.window.decorView)
        .filterIsInstance<NativeReaderPages>().single { it.isShown && it.hasWindowFocus() }
    private fun await(scenario: ActivityScenario<MainActivity>, name: String, ready: (MainActivity) -> Boolean) {
        val until = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < until) {
            var done = false
            scenario.onActivity { OrdinaryMainActivityScope.verify(it); assertNull(model(it).error); done = ready(it) }
            if (done) return
            SystemClock.sleep(25)
        }
        throw AssertionError("Timed out: $name")
    }

    // Locate the unique authored magenta quadrant ONCE in Original. Fixed relative witnesses
    // then address all four quadrants and adjacent paper in every committed window/zoom.
    // Dark screenshots cannot choose their own passing locations or substitute model pixels.
    private fun locateOriginal(bitmap: Bitmap): List<Anchor> {
        var left = bitmap.width; var top = bitmap.height; var right = -1; var bottom = -1
        for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) if (bitmap.getPixel(x, y) == Color.MAGENTA) {
            left = minOf(left, x); top = minOf(top, y); right = maxOf(right, x); bottom = maxOf(bottom, y)
        }
        assertTrue("Actual decoded authored quadrant must exist", right - left >= 12 && bottom - top >= 8)
        val w = (right - left + 1).toFloat(); val h = (bottom - top + 1).toFloat()
        fun at(name: String, dx: Float, dy: Float, color: Int?) = Anchor(name,
            (left + dx * w) / bitmap.width, (top + dy * h) / bitmap.height, color)
        val result = listOf(at("magenta", .5f, .5f, Color.MAGENTA), at("white", 1.5f, .5f, Color.WHITE),
            at("black", .5f, 1.5f, Color.BLACK), at("green", 1.5f, 1.5f, Color.GREEN),
            at("paper", 2.2f, .5f, null))
        result.forEach { a ->
            assertTrue(a.x in 0f..1f && a.y in 0f..1f)
            assertEquals(a.name, a.color ?: DocumentColors.palette(original).background,
                bitmap.getPixel((a.x * bitmap.width).toInt(), (a.y * bitmap.height).toInt()))
        }
        return result
    }

    private fun stamp(activity: MainActivity, file: File, settings: ThemeSettings, zoom: Float): Stamp? {
        val m = model(activity)
        check(m.source == Uri.fromFile(file) && m.readerVisible && !m.textMode && !m.horizontalPages)
        if (m.loading || m.pageLoading || m.effectiveSettings != settings || m.viewport.zoom != zoom) return null
        val p = nativeTestViews(activity.window.decorView).filterIsInstance<NativeReaderPages>()
            .singleOrNull { it.isShown && it.hasWindowFocus() } ?: return null
        if (p.hasPendingAdapterUpdates() || p.isLayoutRequested || p.isComputingLayout) return null
        val raster = m.pageImages[0] ?: return null
        if (p.displayedPageBitmap(0) !== raster.bitmap || p.displayedPagePose(0) != m.viewport) return null
        val g = p.pageGeometry(0) ?: return null
        val row = p.layoutManager?.findViewByPosition(0) ?: return null
        if (row.isLayoutRequested) return null
        val bounds = Rect().also { if (!p.getLocalVisibleRect(it)) return null }
        val location = IntArray(2).also(p::getLocationInWindow)
        bounds.offset(location[0], location[1])
        val points = anchors.map { a ->
            val point = g.itemAt(a.x, a.y * g.fullHeight)
            val x = (location[0] + row.left + point.x).toInt()
            val y = (location[1] + row.top + point.y).toInt()
            if (!bounds.contains(x - 3, y - 3) || !bounds.contains(x + 3, y + 3)) return null
            x to y
        }
        val detail = m.pageDetails[0]?.bitmap
        return Stamp(m.documentId, raster.bitmap, raster.bitmap.generationId, detail, detail?.generationId,
            m.viewport, bounds, points, listOf(g.source.left, g.source.top, g.source.right, g.source.bottom,
                g.fullHeight, g.centerX, g.centerY, g.scale), p.hasActiveSelection(m.documentId))
    }

    private fun capture(scenario: ActivityScenario<MainActivity>, file: File, settings: ThemeSettings,
        zoom: Float, phase: String, checkPaint: Boolean = true) {
        report.put("phase", phase)
        await(scenario, phase) { stamp(it, file, settings, zoom) != null }
        lateinit var root: View
        lateinit var committed: Stamp
        scenario.onActivity { root = it.window.decorView }
        val bitmap = copyOwnedCommittedWindow(scenario, root, phase, { frame: Stamp ->
            committed = frame; Rect(frame.bounds)
        }, SystemClock.uptimeMillis() + 10_000, OrdinaryMainActivityScope::verify) {
            stamp(it, file, settings, zoom)
        }
        try {
            val output = File(directory, "$phase.png")
            check(output.createNewFile()); output.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            val samples = JSONArray()
            val row = JSONObject().put("phase", phase).put("png", output.name).put("sha256", sha(output.readBytes()))
                .put("bytes", output.length()).put("committed", true).put("zoom", zoom.toDouble())
                .put("selected", committed.selected).put("paintAsserted", checkPaint).put("samples", samples)
                .put("width", bitmap.width).put("height", bitmap.height).put("documentId", committed.epoch)
                .put("bounds", JSONArray(listOf(committed.bounds.left, committed.bounds.top, committed.bounds.right, committed.bounds.bottom)))
                .put("geometry", JSONArray(committed.geometry))
            report.getJSONArray("captures").put(row) // Persist observed PNG/values before failing an oracle.
            anchors.forEachIndexed { index, a ->
                val point = committed.points[index]
                val x = point.first - committed.bounds.left; val y = point.second - committed.bounds.top
                val expected = a.color ?: DocumentColors.palette(settings).background
                var maxDelta = 0
                for (dy in -2..2) for (dx in -2..2) {
                    val actual = bitmap.getPixel(x + dx, y + dy)
                    for (shift in 0..24 step 8) maxDelta = maxOf(maxDelta,
                        kotlin.math.abs((actual ushr shift and 255) - (expected ushr shift and 255)))
                }
                samples.put(JSONObject().put("name", a.name).put("x", x).put("y", y)
                    .put("expected", expected).put("center", bitmap.getPixel(x, y)).put("maxChannelDelta", maxDelta))
                if (checkPaint) assertTrue("$phase ${a.name}: committed 5x5 authored interior/paper, delta=$maxDelta", maxDelta <= 2)
            }
        } finally { bitmap.recycle() }
    }

    private fun selectWord(scenario: ActivityScenario<MainActivity>, file: File, expectedText: String, word: String) {
        scenario.onActivity { model(it).requestPageText(0, model(it).documentId) }
        await(scenario, "measured real reflow text") { model(it).pageText[0] != null }
        var held: PointF? = null
        var down = 0L
        lateinit var p: NativeReaderPages
        var failure: Throwable? = null
        fun event(action: Int, point: PointF): Boolean {
            val e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, point.x, point.y, 0)
            e.source = InputDevice.SOURCE_TOUCHSCREEN
            return try { p.dispatchTouchEvent(e) } finally { e.recycle() }
        }
        try {
            scenario.onActivity { activity ->
                requireNotNull(stamp(activity, file, dark, 1.5f)); p = pages(activity)
                assertNull(nativeTestAction(p, "Copy selected text"))
                val layout = requireNotNull(model(activity).pageText[0])
                assertEquals("Image display slots must not alter logical text/UTF-16 offsets", expectedText, layout.text)
                val start = expectedText.indexOf(word)
                assertTrue(start >= 0)
                val boxes = layout.selectionBoxes.filter { it.end > start && it.start < start + word.length }
                assertTrue(boxes.isNotEmpty())
                val g = requireNotNull(p.pageGeometry(0))
                val row = requireNotNull(p.layoutManager?.findViewByPosition(0))
                val point = g.itemAt((boxes.minOf { it.left } + boxes.maxOf { it.right }) / 2f,
                    (boxes.minOf { it.top } + boxes.maxOf { it.bottom }) / 2f * g.fullHeight)
                val visible = Rect().also { assertTrue(row.getLocalVisibleRect(it)) }
                assertTrue(visible.contains(point.x.toInt(), point.y.toInt()))
                held = PointF(row.left + point.x, row.top + point.y); down = SystemClock.uptimeMillis()
                assertTrue(event(MotionEvent.ACTION_DOWN, requireNotNull(held)))
            }
            await(scenario, "real held word selection") { p.hasActiveSelection(model(it).documentId) }
            scenario.onActivity { assertTrue(event(MotionEvent.ACTION_UP, requireNotNull(held))); held = null }
            await(scenario, "visible enabled Copy") { activity ->
                nativeTestTextAction(activity.window.decorView, "Copy")?.let { it.isEnabled && it.isClickable } == true
            }
        } catch (caught: Throwable) { failure = caught; throw caught }
        finally {
            held?.let { point -> try { scenario.onActivity { if (p.isAttachedToWindow) event(MotionEvent.ACTION_CANCEL, point) } }
                catch (cleanup: Throwable) { failure?.addSuppressed(cleanup) ?: throw cleanup } }
        }
    }

    // Local adaptation of nativeTestCopyCrossElement: same clipboard ownership/restoration,
    // but activates the shown production toolbar button rather than an accessibility action.
    private fun copyVisible(pages: NativeReaderPages, root: View, expected: String, assertOwner: () -> Unit) {
        assertOwner()
        val clipboard = requireNotNull(pages.context.getSystemService(ClipboardManager::class.java))
        val original = clipboard.primaryClip
        check(original != null || !clipboard.hasPrimaryClip()) { "The original clipboard could not be read safely" }
        check(original?.let { clip -> (0 until clip.itemCount).all {
            val item = clip.getItemAt(it)
            item.uri == null && item.intent == null && item.text != null
        } } != false) { "A restorable plain-text clipboard is required" }
        val button = requireNotNull(nativeTestTextAction(root, "Copy"))
        check(button.isEnabled && button.isClickable && nativeTestBounds(button) != null)
        val action = { button.performClick() }
        val sentinel = "alldoc-cross-element-${UUID.randomUUID()}"
        val sentinelMarker = UUID.randomUUID().toString()
        val copyMarker = UUID.randomUUID().toString()
        fun marked(clip: ClipData?, marker: String) =
            clip?.description?.extras?.getString(NATIVE_READER_COPY_TEST_MARKER) == marker
        fun matches(clip: ClipData?, label: String, text: String): Boolean {
            if (clip == null || clip.itemCount != 1) return false
            val item = clip.getItemAt(0)
            return clip.description.label?.toString() == label &&
                clip.description.mimeTypeCount == 1 && clip.description.getMimeType(0) == "text/plain" &&
                item.uri == null && item.intent == null && item.htmlText == null && item.text?.toString() == text
        }
        var attemptedSentinel = false
        var sentinelTime: Long? = null
        var resultTime: Long? = null
        var primaryFailure: Throwable? = null
        try {
            assertOwner()
            val prior = clipboard.primaryClip
            check(nativeTestSameRestorableClip(original, prior) &&
                original?.description?.timestamp == prior?.description?.timestamp &&
                (prior != null || !clipboard.hasPrimaryClip())) { "Clipboard changed before the range test's first write" }
            val sentinelClip = ClipData.newPlainText(sentinel, sentinel).apply {
                description.extras = PersistableBundle().apply { putString(NATIVE_READER_COPY_TEST_MARKER, sentinelMarker) }
            }
            attemptedSentinel = true
            clipboard.setPrimaryClip(sentinelClip)
            report.put("clipboardSentinelWritten", true)
            assertOwner()
            val marker = requireNotNull(clipboard.primaryClip)
            check(marked(marker, sentinelMarker) && matches(marker, sentinel, sentinel)) { "Clipboard changed before Copy" }
            val writtenAt = marker.description.timestamp
            sentinelTime = writtenAt
            val copied = pages.withSelectionCopyMarkerForTest(copyMarker) { action() }
            val result = clipboard.primaryClip
            val observedResultTime = result?.takeIf { marked(it, copyMarker) }?.description?.timestamp
            resultTime = observedResultTime
            if (!copied || observedResultTime == null || observedResultTime < writtenAt ||
                !matches(result, "Document text", expected))
                fail("Copy must produce the exact authored range in a new plain-text clip: " +
                    nativeTestRangeCopyReadback(copied, result, sentinel, writtenAt, expected))
            report.put("visibleCopyVerified", true).put("copiedText", expected)
            report.getJSONArray("copiedWords").put(expected)
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            if (attemptedSentinel) try {
                assertOwner()
                val current = clipboard.primaryClip
                val timestamp = current?.description?.timestamp
                // A write may have reached Android before an exception prevented its first readback.
                val ownSentinel = marked(current, sentinelMarker) && (sentinelTime == null || timestamp == sentinelTime)
                val ownResult = marked(current, copyMarker) && (resultTime == null || timestamp == resultTime)
                check(ownSentinel || ownResult) { "Clipboard ownership changed; current contents preserved" }
                if (original == null) clipboard.clearPrimaryClip() else clipboard.setPrimaryClip(original)
                check(nativeTestSameRestorableClip(original, clipboard.primaryClip) &&
                    (original != null || !clipboard.hasPrimaryClip())) { "Clipboard restoration readback differs" }
                report.put("clipboardRestored", true)
            } catch (cleanup: Throwable) {
                primaryFailure?.addSuppressed(cleanup) ?: throw cleanup
            }
        }
    }
}
