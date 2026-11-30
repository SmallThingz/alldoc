package app.smallthingz.alldoc.ui

import android.app.ActivityManager
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.OwnedReaderActivityInvoker
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.internal.platform.ServiceLoaderWrapper
import androidx.test.internal.platform.app.ActivityInvoker
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import app.smallthingz.alldoc.sources.ExampleDocuments
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.PageTextScope
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.state.ViewportState
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Calibrates the current standalone image-and-label publication before a literal can be pinned. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class BundledDiagramNormalLabelDiagnosticTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val original = ThemeSettings(ReadingMode.ORIGINAL, paper = false, tint = false)

    private companion object {
        const val MERMAID_SHA = "7d4db9a39b661fa5e81969ca7fa6bd5b08140fe6e835a4edfb0c932f4c6bc00f"
        const val GRAPHVIZ_SHA = "0e9075a8e6b75b18383e24cb840f74d9f21963092b010aea0c94bd3a0de1b4ac"
    }

    @Test(timeout = 45_000)
    fun bundledMermaidNormalPublishesMeasuredRangeCandidates() {
        diagnose("example-flow.mmd", "text/vnd.mermaid", MERMAID_SHA, "Start", "Review")
    }

    @Test(timeout = 45_000)
    fun bundledGraphvizNormalPublishesMeasuredRangeCandidates() {
        diagnose("reading-flow.dot", "text/vnd.graphviz", GRAPHVIZ_SHA, "document", "preview")
    }

    @Test(timeout = 45_000)
    fun bundledMermaidNormalCopiesMeasuredLabelRange() {
        diagnose("example-flow.mmd", "text/vnd.mermaid", MERMAID_SHA, "Start", "Review", expectedCopy = "Start\nReview")
    }

    @Test(timeout = 45_000)
    fun bundledGraphvizNormalCopiesMeasuredLabelRange() {
        diagnose("reading-flow.dot", "text/vnd.graphviz", GRAPHVIZ_SHA, "document", "preview", expectedCopy = "document\npreview")
    }

    @Test(timeout = 45_000)
    fun bundledGvNormalCopiesStartAndReviewLabels() {
        diagnose("example-flow.gv", "text/vnd.graphviz",
            "18e1bdc60f8a1a851fb1e486759b83392e4ce4cda3ae6975e0c3ff0d709142e0",
            "start", "review", expectedCopy = "start\nreview")
    }

    internal fun verifyBundledMermaidAlias(extension: String, mime: String, sha256: String) {
        require(extension == "mermaid" && mime == "text/vnd.mermaid" && sha256 == MERMAID_SHA)
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 29)
        val example = ExampleDocuments.list(instrumentation.targetContext).single { it.id == "diagrams-$extension" }
        assertEquals(extension, example.extension)
        assertEquals("examples/diagrams/example-flow.$extension", example.asset)
        assertEquals(mime, example.mime)
        assertEquals(sha256, example.sha256)
        diagnose(example.name, mime, sha256, "Start", "Review", expectedCopy = "Start\nReview")
    }

    private fun diagnose(name: String, mime: String, sha: String, first: String, last: String, expectedCopy: String? = null) {
        val scope = if (expectedCopy == null) "mounted_Normal_label_calibration" else "mounted_Normal_label_range_copy"
        val report = JSONObject().put("asset", name).put("sha256", sha).put("scope", scope)
            .put("phase", "fixture").put("clipboardWritten", false)
        try {
            val bytes = instrumentation.targetContext.assets.open("examples/diagrams/$name").use { it.readBytes() }
            assertEquals(sha, MessageDigest.getInstance("SHA-256").digest(bytes).toHexString())
            ReaderPersistenceTest().Fixture().use { fixture ->
                fixture.store.saveCopySettings(CopySettings(enabled = false))
                val source = File(fixture.context.filesDir, name).apply { writeBytes(bytes) }
                val uri = Uri.fromFile(source)
                fixture.launch(width = 0)
                fixture.act { it.setAppearance(original) }
                fixture.stateBarrier()
                val reader = fixture.reader
                checkFixtureAdmission()
                var failure: Throwable? = null
                try {
                    launchReaderTestActivity().use { scenario ->
                        var mounted: NativeReaderDocumentRoute? = null
                        var binding: Job? = null
                        var held = false
                        var down = 0L
                        var epoch = -1L
                        lateinit var pages: NativeReaderPages
                        lateinit var base: ReaderPageImage
                        lateinit var labelRaster: ReaderPageImage
                        var width = 0
                        var height = 0
                        lateinit var point: PointF
                        var windowFailure: Throwable? = null
                        fun pointer(action: Int) = dispatch(pages, down, action, point)
                        fun owner(activity: ReaderTestActivity) {
                            assertEquals(epoch, reader.documentId)
                            assertEquals(uri, reader.source)
                            assertEquals(sha, reader.documentHash)
                            assertNull(reader.error)
                            assertTrue("The admitted diagram remains open", reader.readerVisible)
                            assertFalse("The fixture must remain in rendered Normal view", reader.textMode || reader.horizontalPages)
                            assertEquals(original, reader.effectiveSettings)
                            assertEquals(ViewportState(), reader.viewport)
                            assertSame(activity.window.decorView, pages.rootView)
                            assertTrue(pages.isAttachedToWindow && pages.isShown && pages.hasWindowFocus())
                        }
                        try {
                            report.put("phase", "base_pending")
                            // A fresh standalone diagram opens in Present. Request Normal only
                            // after the real admission has restored its initial view, before the
                            // mounted route can bind or draw a Present surface.
                            scenario.onActivity {
                                reader.open(uri, mimeHint = mime)
                                epoch = reader.documentId
                            }
                            await(scenario, "current Original Normal diagram page") { activity ->
                                assertNull(reader.error)
                                if (reader.loading) return@await false
                                val route = mounted
                                if (route == null) {
                                    val info = reader.info ?: return@await false
                                    assertEquals(epoch, reader.documentId)
                                    assertEquals(uri, reader.source)
                                    assertEquals(sha, reader.documentHash)
                                    assertTrue("The admitted diagram must be open", reader.readerVisible)
                                    if (name == "example-flow.mermaid") {
                                        assertEquals(mime, info.mimeType)
                                        assertEquals("mermaid", info.format)
                                    }
                                    assertEquals("DIAGRAM", info.fidelity)
                                    assertEquals(1, info.pageCount)
                                    assertTrue("This real diagram must support rendered labels", info.supportsRenderedLabels)
                                    report.put("initialHorizontalPages", reader.horizontalPages)
                                        .put("initialTextMode", reader.textMode).put("requestedView", "Normal")
                                    reader.choosePageView(false, epoch)
                                    assertFalse("The admitted diagram must enter Normal before route mount",
                                        reader.horizontalPages || reader.textMode)
                                    val normal = NativeReaderDocumentRoute(activity, reader, {}, {}, {})
                                    mounted = normal
                                    activity.setContentView(normal.view)
                                    binding = activity.lifecycleScope.launch { reader.changes.collect { normal.bind(true) } }
                                    normal.bind(true)
                                    return@await false
                                }
                                val view = nativeTestViews(route.view).filterIsInstance<NativeReaderPages>()
                                    .singleOrNull { it.isShown && it.hasWindowFocus() } ?: return@await false
                                val layout = view.layoutManager as? LinearLayoutManager ?: return@await false
                                if (layout.orientation != RecyclerView.VERTICAL || view.hasPendingAdapterUpdates()) return@await false
                                val raster = reader.pageImages[0] ?: return@await false
                                if (view.displayedPageBitmap(0) !== raster.bitmap || view.pageGeometry(0) == null ||
                                    view.isLayoutRequested || reader.loading || reader.pageLoading) return@await false
                                pages = view
                                base = raster
                                width = raster.bitmap.width
                                height = raster.bitmap.height
                                owner(activity)
                                assertEquals(1, reader.info?.pageCount)
                                assertTrue(reader.info?.supportsRenderedLabels == true)
                                assertNull("Record the initial ordinary base before triggering label measurement", base.renderedLabels)
                                true
                            }
                            scenario.onActivity { activity ->
                                owner(activity)
                                assertSame(base, reader.pageImages[0])
                                val row = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                                val geometry = requireNotNull(pages.pageGeometry(0))
                                val a = geometry.itemAt(geometry.source.left, geometry.source.top)
                                val b = geometry.itemAt(geometry.source.right, geometry.source.bottom)
                                val visible = Rect().also { assertTrue(row.getLocalVisibleRect(it)) }
                                val area = RectF(visible)
                                assertTrue(area.intersect(a.x, a.y, b.x, b.y))
                                area.offset(row.left.toFloat(), row.top.toFloat())
                                assertTrue(area.intersect(pages.paddingLeft.toFloat(), pages.paddingTop.toFloat(),
                                    (pages.width - pages.paddingRight).toFloat(), (pages.height - pages.paddingBottom).toFloat()))
                                // With no cached labels, a hold on admitted page art requests measurement.
                                point = PointF(area.centerX(), area.centerY())
                                report.put("phase", "awaiting_current_labels").put("heldPoint", point.toString())
                                    .put("baseWidth", width).put("baseHeight", height)
                                down = SystemClock.uptimeMillis()
                                held = true
                                assertTrue("The visible Normal page must admit the hold", pointer(MotionEvent.ACTION_DOWN))
                            }
                            await(scenario, "current rendered labels while the authored page hold is live") { activity ->
                                owner(activity)
                                val raster = reader.pageImages[0] ?: return@await false
                                val labels = raster.renderedLabels ?: return@await false
                                if (pages.displayedPageBitmap(0) !== raster.bitmap) return@await false
                                assertNotSame(base, raster)
                                assertEquals(width, raster.bitmap.width)
                                assertEquals(height, raster.bitmap.height)
                                assertEquals(PageTextScope.RENDERED_LABELS, labels.scope)
                                labelRaster = raster
                                report.put("phase", "current_labels_drawn").put("selectionCoverageComplete", labels.complete)
                                    .put("labelOrder", labels.text.take(512)).put("wordBoxes", labels.boxes.size)
                                    .put("glyphBoxes", labels.glyphs.size)
                                recordCandidates(report, pages, labels, first, last)
                                true
                            }
                            scenario.onActivity { activity ->
                                owner(activity)
                                pointer(if (expectedCopy == null) MotionEvent.ACTION_UP else MotionEvent.ACTION_CANCEL)
                                held = false
                                if (expectedCopy != null) pages.clearActiveSelection(epoch)
                            }
                            if (expectedCopy != null) {
                                selectAndCopy(scenario, pages, epoch, labelRaster, first, last, expectedCopy, report) { activity ->
                                    owner(activity)
                                    assertSame("The label publication must belong to the original diagram",
                                        labelRaster, reader.pageImages[0])
                                }
                            }
                        } catch (error: Throwable) {
                            windowFailure = error
                            throw error
                        } finally {
                            try {
                                scenario.onActivity {
                                    try { if (held && pages.isAttachedToWindow) pointer(MotionEvent.ACTION_CANCEL) }
                                    finally { binding?.cancel(); mounted?.dispose() }
                                }
                            } catch (cleanup: Throwable) { windowFailure?.addSuppressed(cleanup) ?: throw cleanup }
                        }
                    }
                } catch (error: Throwable) {
                    failure = error
                    throw error
                } finally {
                    try {
                        assertArrayEquals(bytes, source.readBytes())
                        if (expectedCopy != null) report.put("sourceBytesVerified", true)
                    }
                    catch (verification: Throwable) { failure?.addSuppressed(verification) ?: throw verification }
                }
            }
        } catch (error: Throwable) {
            report.put("failure", error.javaClass.simpleName)
            throw error
        } finally {
            val marker = if (expectedCopy == null) "ALLDOC_DIAGRAM_NORMAL_LABELS" else "ALLDOC_DIAGRAM_NORMAL_COPY"
            instrumentation.sendStatus(2, Bundle().apply { putString("stream", "$marker $report\n") })
        }
    }

    private fun selectAndCopy(scenario: ActivityScenario<ReaderTestActivity>, pages: NativeReaderPages, epoch: Long,
        raster: ReaderPageImage, first: String, last: String, expected: String, report: JSONObject,
        assertOwner: (ReaderTestActivity) -> Unit) {
        val labels = requireNotNull(raster.renderedLabels)
        assertTrue("Both labels must have visible measured geometry in order", report.getBoolean("candidateOrderConfirmed"))
        assertEquals("The current publication must match the source64 calibration", expected, report.getString("measuredSpan"))
        val endpoints = report.getJSONArray("candidateEndpoints")
        val begin = endpoints.getJSONObject(0)
        val end = endpoints.getJSONObject(1)
        val startOffset = begin.getInt("offset")
        val firstEnd = startOffset + first.length
        val lastStart = end.getInt("offset")
        val endOffset = lastStart + last.length
        assertEquals("The first measured label must still start the calibrated span", 0, startOffset)
        assertEquals(firstEnd + 1, lastStart)
        assertEquals(expected, labels.text.substring(startOffset, endOffset))
        val startHit = begin.getJSONArray("verifiedWordHit")
        val start = PointF(startHit.getDouble(0).toFloat(), startHit.getDouble(1).toFloat())
        val field = NativeReaderPages::class.java.getDeclaredField("selection").apply { isAccessible = true }
        fun controller() = field.get(pages) as NativePageSelectionController
        fun owns(activity: ReaderTestActivity) {
            activity.verifyTestDisplay()
            assertOwner(activity)
            assertSame("Only the drawn bitmap can own these label coordinates", raster.bitmap, pages.displayedPageBitmap(0))
        }
        fun rangeMatches(from: Int, until: Int, text: String): Boolean = controller().rangeOn(0)?.let { range ->
            range.cachedPage === labels && range.startOffset == from && range.endOffset == until && range.text == text
        } == true

        var down = 0L
        var held: PointF? = null
        var primary: Throwable? = null
        try {
            report.put("phase", "selecting_first_label")
            scenario.onActivity { activity ->
                owns(activity)
                assertFalse("The calibration hold cannot supply the Copy selection", pages.hasActiveSelection(epoch))
                assertEquals(first, nativePageWordSelection(0, labels, start)?.text)
                val touch = visibleLabelPoint(pages, start)
                down = SystemClock.uptimeMillis()
                held = touch
                assertTrue(dispatch(pages, down, MotionEvent.ACTION_DOWN, touch))
            }
            await(scenario, "the held first label from the current raster") { activity ->
                owns(activity)
                rangeMatches(startOffset, firstEnd, first)
            }
            report.put("phase", "extending_to_second_label")
            scenario.onActivity { activity ->
                owns(activity)
                assertTrue(rangeMatches(startOffset, firstEnd, first))
                val geometry = requireNotNull(pages.pageGeometry(0))
                val distanceScale = PointF(1f, geometry.fullHeight)
                // Target an interior point on the forward side of the measured final glyph.
                // No device coordinates from the calibration are replayed as touches.
                val target = requireNotNull(labels.glyphs.asSequence()
                    .filter { it.start >= lastStart && it.end == endOffset && !it.approximateCaret }
                    .filter { it.left < it.right && it.top < it.bottom }
                    .map { glyph ->
                        val advance = if (labels.isRtl(glyph)) .25f else .75f
                        PointF(glyph.left + (glyph.right - glyph.left) * advance, (glyph.top + glyph.bottom) / 2f)
                    }.firstOrNull { nativeNearestBoundary(labels, it, distanceScale, firstEnd) == endOffset }) {
                    "The measured final glyph must have an interior hit for its end boundary"
                }
                val touch = visibleLabelPoint(pages, target)
                report.put("selectedStartOffset", startOffset).put("targetEndOffset", endOffset)
                    .put("rangeStart", start.toString()).put("rangeEnd", target.toString())
                held = touch
                assertTrue(dispatch(pages, down, MotionEvent.ACTION_MOVE, touch))
                val released = dispatch(pages, down, MotionEvent.ACTION_UP, touch)
                held = null
                assertTrue(released)
            }
            await(scenario, "the exact two-label selection and native Copy action") { activity ->
                owns(activity)
                rangeMatches(startOffset, endOffset, expected) && nativeTestAction(pages, "Copy selected text") != null
            }
            report.put("phase", "copying_measured_range")
            scenario.onActivity { activity ->
                nativeTestCopyCrossElement(pages, expected,
                    onRestored = { report.put("clipboardRestored", true) },
                    onSentinelWritten = { report.put("clipboardWritten", true) },
                    onExactCopy = { report.put("exactCopyVerified", true).put("copiedText", expected) }) {
                    owns(activity)
                    assertTrue(rangeMatches(startOffset, endOffset, expected))
                }
                report.put("phase", "copied")
            }
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            val pending = held
            if (pending != null) try {
                scenario.onActivity {
                    if (pages.isAttachedToWindow) dispatch(pages, down, MotionEvent.ACTION_CANCEL, pending)
                }
            } catch (cleanup: Throwable) { primary?.addSuppressed(cleanup) ?: throw cleanup }
        }
    }

    private fun visibleLabelPoint(pages: NativeReaderPages, normalized: PointF): PointF {
        val row = requireNotNull(pages.layoutManager?.findViewByPosition(0))
        val geometry = requireNotNull(pages.pageGeometry(0))
        val item = geometry.itemAt(normalized.x, normalized.y * geometry.fullHeight)
        val visible = Rect()
        assertTrue("The measured point must be visible on the mounted row",
            row.getLocalVisibleRect(visible) && item.x + row.scrollX >= visible.left && item.x + row.scrollX < visible.right &&
                item.y + row.scrollY >= visible.top && item.y + row.scrollY < visible.bottom)
        val surface = PointF(row.left + item.x, row.top + item.y)
        assertTrue("The measured point must remain in the reading area",
            surface.x >= pages.paddingLeft && surface.x < pages.width - pages.paddingRight &&
                surface.y >= pages.paddingTop && surface.y < pages.height - pages.paddingBottom)
        return surface
    }

    private fun dispatch(pages: NativeReaderPages, down: Long, action: Int, point: PointF): Boolean {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, point.x, point.y, 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        return try { pages.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    private fun recordCandidates(report: JSONObject, pages: NativeReaderPages, labels: PageText, first: String, last: String) {
        val geometry = requireNotNull(pages.pageGeometry(0))
        val row = requireNotNull(pages.layoutManager?.findViewByPosition(0))
        val visible = Rect()
        val hasVisible = row.getLocalVisibleRect(visible)
        val candidates = JSONArray()
        val ranges = listOf(first, last).map { word ->
            val start = labels.text.indexOf(word)
            val end = start + word.length
            val unique = start >= 0 && labels.text.indexOf(word, start + 1) == -1 &&
                (start == 0 || !labels.text[start - 1].isLetterOrDigit()) &&
                (end == labels.text.length || !labels.text[end].isLetterOrDigit())
            val boxes = if (unique) labels.boxes.filter { it.start >= start && it.end <= end &&
                it.left < it.right && it.top < it.bottom } else emptyList()
            val glyphs = if (unique) labels.glyphs.filter { it.start >= start && it.end <= end &&
                it.left < it.right && it.top < it.bottom } else emptyList()
            val measured = unique && (start until end).all { index ->
                boxes.any { index in it.start until it.end } && glyphs.any { index in it.start until it.end }
            }
            val inPage = hasVisible && measured && (boxes + glyphs).all { box ->
                val a = geometry.itemAt(box.left, box.top * geometry.fullHeight)
                val b = geometry.itemAt(box.right, box.bottom * geometry.fullHeight)
                a.x >= visible.left && a.y >= visible.top && b.x <= visible.right && b.y <= visible.bottom &&
                    a.x + row.left >= pages.paddingLeft && b.x + row.left <= pages.width - pages.paddingRight &&
                    a.y + row.top >= pages.paddingTop && b.y + row.top <= pages.height - pages.paddingBottom
            }
            val hit = if (inPage) glyphs.asSequence().map { glyph ->
                PointF((glyph.left + glyph.right) / 2f, (glyph.top + glyph.bottom) / 2f)
            }.firstOrNull { point -> nativePageWordSelection(0, labels, point)?.text == word } else null
            val endpoints = JSONArray(boxes.take(16).map { box ->
                JSONObject().put("start", box.start).put("end", box.end).put("left", box.left.toDouble())
                    .put("top", box.top.toDouble()).put("right", box.right.toDouble()).put("bottom", box.bottom.toDouble())
            })
            candidates.put(JSONObject().put("label", word).put("offset", start).put("unique", unique)
                .put("measured", measured).put("visible", inPage).put("boxes", endpoints)
                .put("verifiedWordHit", hit?.let { JSONArray(listOf(it.x.toDouble(), it.y.toDouble())) } ?: JSONObject.NULL))
            (start until end).takeIf { hit != null }
        }
        val start = ranges[0]
        val end = ranges[1]
        val gap = if (start != null && end != null && start.last < end.first)
            labels.text.substring(start.last + 1, end.first) else null
        val ordered = gap != null && gap.all(Char::isWhitespace)
        report.put("candidateEndpoints", candidates).put("candidateOrderConfirmed", ordered)
        if (ordered) report.put("measuredSpan", labels.text.substring(requireNotNull(start).first, requireNotNull(end).last + 1))
    }

    private fun await(scenario: ActivityScenario<ReaderTestActivity>, phase: String, ready: (ReaderTestActivity) -> Boolean) {
        val end = SystemClock.uptimeMillis() + 9_000
        while (SystemClock.uptimeMillis() < end) {
            var complete = false
            scenario.onActivity { it.verifyTestDisplay(); complete = ready(it) }
            if (complete) return
            SystemClock.sleep(25)
        }
        throw AssertionError("Timed out waiting for $phase; no clipboard qualification")
    }

    private fun checkFixtureAdmission() {
        check(ServiceLoaderWrapper.loadSingleServiceOrNull(ActivityInvoker::class.java) is OwnedReaderActivityInvoker)
        if (InstrumentationRegistry.getArguments().getString("alldocDisplayId") != null) return
        check(instrumentation.targetContext.getSystemService(ActivityManager::class.java).appTasks.isEmpty())
        instrumentation.runOnMainSync {
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            check(Stage.values().filter { it != Stage.DESTROYED }.all { monitor.getActivitiesInStage(it).isEmpty() })
        }
    }
}
