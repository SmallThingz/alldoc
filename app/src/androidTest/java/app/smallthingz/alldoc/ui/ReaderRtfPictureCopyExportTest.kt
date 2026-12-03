package app.smallthingz.alldoc.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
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
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** One real-engine RTF PNG fixture, Original fit, visible range Copy and real TEXT destination. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 30)
class ReaderRtfPictureCopyExportTest {
    @get:Rule val persistence = ReaderActivityPersistenceRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val original = ThemeSettings(ReadingMode.ORIGINAL, paper = false, tint = false)

    private data class Frame(val identity: Long, val pages: NativeReaderPages, val image: Bitmap,
        val generation: Int, val geometry: NativePageGeometry, val rowLeft: Int, val rowTop: Int,
        val bounds: Rect)

    @Test fun normalRangeAcrossPictureMatchesTextExport() {
        val nonce = requireNotNull(InstrumentationRegistry.getArguments().getString("alldocEvidenceNonce"))
        require(nonce.matches(Regex("[0-9a-f]{32}")))
        OrdinaryMainActivityScope.checkAdmission()
        val bytes = instrumentation.context.assets.open(ASSET).use { it.readBytes() }
        assertEquals(470, bytes.size)
        assertEquals(SOURCE_SHA, sha(bytes))
        val directory = File(instrumentation.targetContext.cacheDir, "rtf-picture-copy-export-$nonce")
        check(directory.mkdir()) { "Evidence directory must be fresh" }
        val report = JSONObject().put("schema", 1).put("nonce", nonce).put("status", "incomplete")
            .put("selector", "ReaderRtfPictureCopyExportTest#normalRangeAcrossPictureMatchesTextExport")
            .put("asset", ASSET).put("sourceSha256", SOURCE_SHA).put("sourceBytes", bytes.size)
            .put("expectedCopy", EXPECTED_RANGE).put("expectedBodyPrefix", EXPECTED_EXPORT_PREFIX)
            .put("documentFormat", "RTF").put("embeddedFormat", "PNG").put("appearance", "Original")
            .put("zoom", 1).put("exportKind", "TEXT")
        var failure: Throwable? = null
        try {
            persistence.runOrdinaryFullscreen { scenario ->
                val source = File(persistence.context.cacheDir, "pictured-$nonce.rtf")
                check(source.createNewFile()); source.writeBytes(bytes)
                // Same owned file-URI destination route used by ReaderWorksheetModelTest.
                val destination = File(persistence.context.cacheDir, "pictured-$nonce.txt")
                check(destination.createNewFile())
                destination.writeText("unexported-$nonce", Charsets.UTF_8)
                var bodyFailure: Throwable? = null
                try {
                    scenario.onActivity { model(it).open(Uri.fromFile(source), mimeHint = "application/rtf") }
                    await(scenario, "real RTF open") { model(it).let { m ->
                        !m.loading && m.documentHash == SOURCE_SHA && m.info?.format == "RTF" &&
                            m.info?.supportsPageText == true && m.info?.pageCount == 1
                    } }
                    var identity = 0L
                    scenario.onActivity { model(it).apply {
                        identity = documentId
                        setAppearance(original); choosePageView(false); updateViewport(ViewportState())
                        requestPageText(0, identity)
                    } }
                    report.put("documentId", identity)
                    await(scenario, "Original fit and logical page text") {
                        frame(it, source, identity) != null && model(it).pageText[0] != null
                    }
                    capturePicture(scenario, source, identity, directory, report)
                    selectRange(scenario, source, identity, report)
                    var copied: String? = null
                    scenario.onActivity { activity ->
                        requireNotNull(frame(activity, source, identity))
                        val pages = pages(activity)
                        val clipboard = requireNotNull(activity.getSystemService(ClipboardManager::class.java))
                        var previous: ClipData? = null
                        var restored = false
                        nativeTestCopyCrossElement(pages, EXPECTED_RANGE,
                            onSentinelWritten = { previous = it; report.put("clipboardSentinelWritten", true) },
                            onExactCopy = {
                                copied = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
                                assertEquals(EXPECTED_RANGE, copied)
                                report.put("copiedText", copied).put("exactCopyVerified", true)
                            },
                            onRestored = {
                                assertTrue(nativeTestSameRestorableClip(previous, clipboard.primaryClip))
                                assertTrue(previous != null || !clipboard.hasPrimaryClip())
                                restored = true; report.put("clipboardRestored", true)
                            },
                            copyAction = {
                                val button = requireNotNull(nativeTestTextAction(activity.window.decorView, "Copy"))
                                check(button.isEnabled && button.isClickable && nativeTestBounds(button) != null)
                                button.performClick().also { report.put("visibleCopyAccepted", it) }
                            }) {
                            OrdinaryMainActivityScope.verify(activity)
                            requireNotNull(frame(activity, source, identity))
                        }
                        assertTrue(restored)
                        assertTrue(requireNotNull(nativeTestAction(pages, "Clear text selection"))())
                        assertNull(nativeTestAction(pages, "Copy selected text"))
                        val m = model(activity)
                        assertNull(m.exportResult); assertNull(m.exportFailure)
                        assertFalse(m.exporting)
                        assertNotNull(m.prepareExport(ReaderModel.ExportKind.TEXT, identity))
                        m.export(Uri.fromFile(destination))
                    }
                    await(scenario, "completed real TEXT export") { activity ->
                        val m = model(activity)
                        assertEquals(identity, m.documentId)
                        assertEquals(Uri.fromFile(source), m.source)
                        assertEquals(SOURCE_SHA, m.documentHash)
                        assertNull(m.exportFailure)
                        val result = m.exportResult
                        if (!m.exporting && result != null) {
                            assertEquals(identity, result.documentId)
                            assertEquals(Uri.fromFile(destination), result.destination)
                            assertEquals("text/plain", result.mime)
                            true
                        } else false
                    }
                    val exportedBytes = destination.readBytes()
                    val exported = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(exportedBytes)).toString()
                    assertExactPrefix("TEXT export", EXPECTED_EXPORT_PREFIX, exported)
                    val start = exported.indexOf(EXPECTED_RANGE)
                    assertTrue(start >= 0)
                    assertEquals("The fixture has exactly one such range", start, exported.lastIndexOf(EXPECTED_RANGE))
                    assertEquals(EXPECTED_RANGE, exported.substring(start, start + EXPECTED_RANGE.length))
                    assertEquals(copied, exported.substring(start, start + EXPECTED_RANGE.length))
                    assertFalse("No image-slot or bidi layout controls in this ASCII fixture", exported.any {
                        it == '\uFFFC' || it == '\u200B' || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' ||
                            (it.code < 32 && it != '\n' && it != '\r' && it != '\t')
                    })
                    val kept = File(directory, "export.txt")
                    check(kept.createNewFile()); kept.writeBytes(exportedBytes)
                    report.put("exportSha256", sha(exportedBytes)).put("exportBytes", exportedBytes.size)
                        .put("exportFile", kept.name).put("exportCompleted", true).put("copyMatchesExportRange", true)
                } catch (caught: Throwable) { bodyFailure = caught; throw caught }
                finally {
                    try {
                        assertArrayEquals("Owned source must remain byte-exact", bytes, source.readBytes())
                        assertArrayEquals("Packaged source must remain byte-exact", bytes,
                            instrumentation.context.assets.open(ASSET).use { it.readBytes() })
                        report.put("sourceSha256After", sha(source.readBytes())).put("sourceBytesPreserved", true)
                        // Persistence rule drains the reader before retiring its exact private files.
                    } catch (cleanup: Throwable) { bodyFailure?.addSuppressed(cleanup) ?: throw cleanup }
                }
            }
            // runOrdinaryFullscreen has now checked exact-task retirement and caller restoration.
            report.put("callerScopeReturned", true).put("status", "pass")
        } catch (caught: Throwable) {
            failure = caught; report.put("failure", "${caught.javaClass.name}: ${caught.message}"); throw caught
        } finally {
            try {
                val receipt = File(directory, "receipt.json")
                check(receipt.createNewFile()); receipt.writeText(report.toString(2))
                instrumentation.addResults(Bundle().apply {
                    putString("alldoc.rtf.copyExport.receipt", "cache/${directory.name}/receipt.json")
                })
            } catch (cleanup: Throwable) { failure?.addSuppressed(cleanup) ?: throw cleanup }
        }
    }

    private fun model(activity: MainActivity) = ViewModelProvider(activity)[ReaderModel::class.java]
    private fun pages(activity: MainActivity) = nativeTestViews(activity.window.decorView)
        .filterIsInstance<NativeReaderPages>().single { it.isShown && it.hasWindowFocus() }

    private fun frame(activity: MainActivity, source: File, identity: Long): Frame? {
        val m = model(activity)
        check(m.documentId == identity && m.documentHash == SOURCE_SHA && m.source == Uri.fromFile(source))
        check(m.readerVisible && !m.textMode && !m.horizontalPages)
        if (m.loading || m.pageLoading || m.effectiveSettings != original || m.viewport != ViewportState()) return null
        val p = nativeTestViews(activity.window.decorView).filterIsInstance<NativeReaderPages>()
            .singleOrNull { it.isShown && it.hasWindowFocus() } ?: return null
        if (p.hasPendingAdapterUpdates() || p.isLayoutRequested || p.isComputingLayout) return null
        val raster = m.pageImages[0]?.bitmap ?: return null
        if (p.displayedPageBitmap(0) !== raster || p.displayedPagePose(0) != m.viewport) return null
        val g = p.pageGeometry(0) ?: return null
        val row = p.layoutManager?.findViewByPosition(0) ?: return null
        if (row.isLayoutRequested) return null
        val bounds = Rect().also { if (!p.getLocalVisibleRect(it)) return null }
        val origin = IntArray(2).also(p::getLocationInWindow)
        bounds.offset(origin[0], origin[1])
        return Frame(identity, p, raster, raster.generationId, g, row.left, row.top, bounds)
    }

    private fun capturePicture(scenario: ActivityScenario<MainActivity>, source: File, identity: Long,
        directory: File, report: JSONObject) {
        lateinit var root: View
        lateinit var committed: Frame
        scenario.onActivity { root = it.window.decorView }
        val image = copyOwnedCommittedWindow(scenario, root, "original-fit", { value: Frame ->
            committed = value; Rect(value.bounds)
        }, SystemClock.uptimeMillis() + 10_000, OrdinaryMainActivityScope::verify) {
            frame(it, source, identity)
        }
        try {
            val png = File(directory, "original-fit.png")
            check(png.createNewFile()); png.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            // Locate the existing checker in the committed frame's real published raster, then
            // verify its four fixed interior colors in the corresponding owned-window pixels.
            val raster = committed.image
            val colors = listOf(Color.rgb(232, 41, 11), Color.rgb(8, 98, 206),
                Color.rgb(8, 98, 206), Color.rgb(232, 41, 11))
            val samples = JSONArray()
            scenario.onActivity { activity ->
                assertEquals(committed, frame(activity, source, identity))
                val colored = Rect(raster.width, raster.height, 0, 0)
                for (y in 0 until raster.height) for (x in 0 until raster.width) {
                    val color = raster.getPixel(x, y)
                    if (kotlin.math.abs(Color.red(color) - Color.blue(color)) > 100) {
                        colored.left = minOf(colored.left, x); colored.top = minOf(colored.top, y)
                        colored.right = maxOf(colored.right, x + 1); colored.bottom = maxOf(colored.bottom, y + 1)
                    }
                }
                assertTrue("Authored picture must be present", colored.width() >= 20 && colored.height() >= 20)
                colors.forEachIndexed { index, expected ->
                    val x = colored.left + colored.width() * if (index % 2 == 0) .25f else .75f
                    val y = colored.top + colored.height() * if (index < 2) .25f else .75f
                    val point = committed.geometry.itemAt(x / raster.width, y / raster.height * committed.geometry.fullHeight)
                    point.offset(committed.rowLeft.toFloat(), committed.rowTop.toFloat())
                    exposed(activity, committed.pages, point)
                    val at = IntArray(2).also(committed.pages::getLocationInWindow)
                    val px = (at[0] + point.x - committed.bounds.left).toInt()
                    val py = (at[1] + point.y - committed.bounds.top).toInt()
                    assertTrue(px in 1 until image.width - 1 && py in 1 until image.height - 1)
                    for (dy in -1..1) for (dx in -1..1) {
                        val actual = image.getPixel(px + dx, py + dy)
                        for (shift in 0..24 step 8) assertTrue("Authored checker interior",
                            kotlin.math.abs((expected ushr shift and 255) - (actual ushr shift and 255)) <= 2)
                    }
                    samples.put(JSONObject().put("x", px).put("y", py).put("expectedArgb", expected))
                }
            }
            report.put("pictureWitness", samples).put("originalPngSha256", sha(png.readBytes()))
        } finally { image.recycle() }
    }

    private fun selectRange(scenario: ActivityScenario<MainActivity>, source: File, identity: Long, report: JSONObject) {
        lateinit var p: NativeReaderPages
        lateinit var measuredFrame: Frame
        lateinit var initialTip: PointF
        lateinit var targetTip: PointF
        var down = 0L
        var held: PointF? = null
        var failure: Throwable? = null
        fun send(action: Int, point: PointF) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, point.x, point.y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { assertTrue(p.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
        try {
            scenario.onActivity { activity ->
                measuredFrame = requireNotNull(frame(activity, source, identity)); p = pages(activity)
                assertNull(nativeTestAction(p, "Copy selected text"))
                val text = requireNotNull(model(activity).pageText[0])
                assertExactPrefix("Page text before selection", EXPECTED_PAGE_PREFIX, text.text)
                val start = text.text.indexOf(EXPECTED_RANGE)
                assertTrue(start >= 0); assertEquals(start, text.text.lastIndexOf(EXPECTED_RANGE))
                val boxes = text.selectionBoxes.filter { it.end > start && it.start < start + "Normal".length }
                assertTrue(boxes.isNotEmpty())
                val center = PointF((boxes.minOf { it.left } + boxes.maxOf { it.right }) / 2,
                    (boxes.minOf { it.top } + boxes.maxOf { it.bottom }) / 2)
                // Geometry only: never install this helper's selection into the reader/controller.
                val measuredWord = requireNotNull(nativePageWordSelection(0, text, center))
                assertEquals("Normal", measuredWord.text)
                val end = start + EXPECTED_RANGE.length
                val glyph = text.glyphs.single { it.start == end - 1 && it.end == end }
                assertFalse(glyph.resolvedRtl == true)
                val g = requireNotNull(p.pageGeometry(0))
                val row = requireNotNull(p.layoutManager?.findViewByPosition(0))
                fun mapped(point: PointF) = g.itemAt(point.x, point.y * g.fullHeight).apply {
                    offset(row.left.toFloat(), row.top.toFloat())
                }
                initialTip = mapped(measuredWord.end)
                targetTip = mapped(PointF(glyph.left + (glyph.right - glyph.left) * .9f, (glyph.top + glyph.bottom) / 2))
                val press = mapped(center)
                exposed(activity, p, press); exposed(activity, p, targetTip)
                assertTrue("Range must span separate authored lines", targetTip.y > press.y)
                report.put("rangeStart", start).put("rangeEndExclusive", end)
                down = SystemClock.uptimeMillis(); held = press; send(MotionEvent.ACTION_DOWN, press)
            }
            await(scenario, "real held Normal word") {
                frame(it, source, identity) != null && p.hasActiveSelection(identity)
            }
            scenario.onActivity {
                assertEquals("Measured page must not move during the press", measuredFrame, frame(it, source, identity))
                send(MotionEvent.ACTION_UP, requireNotNull(held)); held = null
            }
            await(scenario, "measured end handle") { endHandle(p) != null }
            scenario.onActivity { activity ->
                assertEquals("Measured page must not move before handle drag", measuredFrame, frame(activity, source, identity))
                val handle = requireNotNull(endHandle(p))
                val at = IntArray(2).also(p::getLocationOnScreen)
                val grip = PointF(handle.exactCenterX() - at[0], handle.exactCenterY() - at[1])
                // Preserve the production controller's original grab-to-endpoint offset.
                val target = PointF(grip.x + targetTip.x - initialTip.x, grip.y + targetTip.y - initialTip.y)
                exposed(activity, p, grip); exposed(activity, p, target)
                down = SystemClock.uptimeMillis(); held = grip; send(MotionEvent.ACTION_DOWN, grip)
                held = target; send(MotionEvent.ACTION_MOVE, target); send(MotionEvent.ACTION_UP, target); held = null
                report.put("selectionDriver", "measured long press, then end-handle touch drag")
            }
            await(scenario, "visible enabled Copy") { activity ->
                frame(activity, source, identity) != null && nativeTestAction(p, "Copy selected text") != null &&
                    nativeTestTextAction(activity.window.decorView, "Copy")?.let { it.isEnabled && it.isClickable } == true
            }
        } catch (caught: Throwable) { failure = caught; throw caught }
        finally {
            held?.let { point -> try { scenario.onActivity { if (p.isAttachedToWindow) send(MotionEvent.ACTION_CANCEL, point) } }
                catch (cleanup: Throwable) { failure?.addSuppressed(cleanup) ?: throw cleanup } }
        }
    }

    private fun endHandle(pages: NativeReaderPages): Rect? {
        val row = pages.layoutManager?.findViewByPosition(0) ?: return null
        val provider = nativeTestSelectionHandleProvider(row) ?: return null
        for (id in 1..2) {
            val node = provider.createAccessibilityNodeInfo(id) ?: continue
            try {
                if (node.contentDescription?.toString() == "Selection end handle" && node.isVisibleToUser)
                    return Rect().also(node::getBoundsInScreen).takeUnless { it.isEmpty }
            } finally { @Suppress("DEPRECATION") node.recycle() }
        }
        return null
    }

    private fun exposed(activity: MainActivity, pages: NativeReaderPages, point: PointF) {
        val at = IntArray(2).also(pages::getLocationInWindow)
        val x = at[0] + point.x; val y = at[1] + point.y
        assertTrue(requireNotNull(nativeTestBounds(pages)).contains(x, y))
        val chrome = nativeTestViews(activity.window.decorView).filterIsInstance<NativeDocumentChrome>().single { it.isShown }
        for (gravity in listOf(Gravity.TOP, Gravity.BOTTOM)) {
            val bar = readerChromeBar(chrome, gravity)
            nativeTestBounds(bar)?.let { assertFalse("Measured point must not be hidden by chrome", it.contains(x, y)) }
        }
    }

    private fun await(scenario: ActivityScenario<MainActivity>, name: String, ready: (MainActivity) -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < deadline) {
            var done = false
            scenario.onActivity { OrdinaryMainActivityScope.verify(it); assertNull(model(it).error); done = ready(it) }
            if (done) return
            SystemClock.sleep(25)
        }
        throw AssertionError("Timed out: $name")
    }

    private fun assertExactPrefix(label: String, expected: String, actual: String) {
        // Only this hash-pinned fixture is read here; keep mismatch output finite and escaped.
        assertTrue("$label prefix mismatch: expected=${JSONObject.quote(expected)}; " +
            "actualPrefix=${JSONObject.quote(actual.take(expected.length + 64))}; actualLength=${actual.length}",
            actual.startsWith(expected))
    }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

    private companion object {
        const val ASSET = "reflow-picture/office-guide.rtf"
        const val SOURCE_SHA = "69cfe8f4fc84818f39ec258e01a0509f7031b42a6cc8e3fc1232f28146df79eb"
        // Independent authored literals; never derived from selection, clipboard, or export output.
        const val EXPECTED_RANGE = "Normal view scrolls vertically.\n\nPresent"
        const val EXPECTED_AUTHORED_BODY_PREFIX = "AllDoc field guide\nNormal view scrolls vertically.\n\nPresent view shows one page at a time."
        // RTF's semantic section title is generated, not authored fixture text. Both current
        // styled page text and TEXT export preserve that title (DocumentParserTest's contract).
        const val EXPECTED_PAGE_PREFIX = "Document\n" + EXPECTED_AUTHORED_BODY_PREFIX
        const val EXPECTED_EXPORT_PREFIX = "Document\n" + EXPECTED_AUTHORED_BODY_PREFIX
    }
}
