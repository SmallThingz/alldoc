package app.smallthingz.alldoc.ui

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ActivityScenario
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import smallthingz.ui.alldoc.AllDocStatusViewport
import smallthingz.ui.reverb.ReverbDesign
import java.io.File

class NativeReaderDocumentRouteTest {
    @Test fun hiddenNoticeInsetsWaitForRevealButVisibleAndInvisibleNoticesRelayout() {
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
                var requests = 0
                val parent = object : FrameLayout(instrumentation.targetContext) {
                    override fun requestLayout() { requests++; super.requestLayout() }
                }.apply { layoutDirection = direction }
                val notice = View(instrumentation.targetContext).apply { visibility = View.GONE }
                val params = FrameLayout.LayoutParams(20, 30, android.view.Gravity.BOTTOM or android.view.Gravity.START)
                parent.addView(notice, params)
                fun layout() {
                    val exact = View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY)
                    parent.measure(exact, exact); parent.layout(0, 0, 400, 400)
                    requests = 0
                }
                fun assertPosition(left: Int, right: Int, bottom: Int) {
                    assertEquals(if (direction == View.LAYOUT_DIRECTION_RTL) 400 - right - 20 else left, notice.left)
                    assertEquals(400 - bottom - 30, notice.top)
                    assertEquals(20, notice.width); assertEquals(30, notice.height)
                }
                layout()
                assertFalse(parent.isLayoutRequested)
                updateReaderSelectionNoticeMargins(notice, 11, 17, 23)
                updateReaderSelectionNoticeMargins(notice, 19, 29, 37)
                assertEquals("Hidden notice must not request an ancestor traversal", 0, requests)
                assertFalse(parent.isLayoutRequested)
                assertSame(params, notice.layoutParams)
                assertEquals(19, params.leftMargin); assertEquals(29, params.rightMargin); assertEquals(37, params.bottomMargin)
                notice.visibility = View.VISIBLE
                assertTrue("Reveal must request the pending margin layout", parent.isLayoutRequested)
                layout(); assertPosition(19, 29, 37)
                for (visibility in listOf(View.VISIBLE, View.INVISIBLE)) {
                    notice.visibility = visibility
                    layout()
                    val bottom = if (visibility == View.VISIBLE) 41 else 47
                    updateReaderSelectionNoticeMargins(notice, 21, 31, bottom)
                    assertTrue("Measured notices must still request layout", parent.isLayoutRequested)
                    assertTrue(requests > 0)
                    layout(); assertPosition(21, 31, bottom)
                    updateReaderSelectionNoticeMargins(notice, 21, 31, bottom)
                    assertEquals(0, requests)
                    assertFalse(parent.isLayoutRequested)
                }
            }
        }
    }

    @Test fun readerPaneKeepsExactWidthAcrossIntrinsicContentAndNotesChanges() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            launchReaderTestActivity().use { scenario ->
                scenario.onActivity { activity ->
                    val route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                    try {
                        // Exercise the production pane container without changing device orientation.
                        val content = (route.view as ViewGroup).getChildAt(0) as LinearLayout
                        val surface = content.getChildAt(0) as FrameLayout
                        val notes = content.getChildAt(1)
                        var intrinsicWidth = 424
                        val measuredWidths = mutableListOf<Int>()
                        val probe = object : View(activity) {
                            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                                measuredWidths += widthMeasureSpec
                                setMeasuredDimension(resolveSize(intrinsicWidth, widthMeasureSpec),
                                    resolveSize(160, heightMeasureSpec))
                            }
                        }
                        surface.addView(probe, FrameLayout.LayoutParams(-1, -1))
                        for (landscape in listOf(true, false)) for (showNotes in listOf(false, true)) {
                            val width = if (landscape) 2307 else 1080
                            val height = if (landscape) 1080 else 2400
                            val notesSize = if (landscape) (width * .4f).toInt() else 480
                            content.orientation = if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
                            surface.layoutParams = if (landscape) LinearLayout.LayoutParams(0, -1, 1f)
                                else LinearLayout.LayoutParams(-1, 0, 1f)
                            notes.layoutParams = if (landscape) LinearLayout.LayoutParams(notesSize, -1)
                                else LinearLayout.LayoutParams(-1, notesSize)
                            notes.visibility = if (showNotes) View.VISIBLE else View.GONE
                            val expectedWidth = width - if (landscape && showNotes) notesSize else 0
                            val expectedHeight = height - if (!landscape && showNotes) notesSize else 0
                            for (nextWidth in listOf(424, 1036, 1440, 2223)) {
                                intrinsicWidth = nextWidth
                                measuredWidths.clear()
                                probe.forceLayout(); surface.forceLayout(); notes.forceLayout(); content.forceLayout()
                                content.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                                content.layout(0, 0, width, height)
                                assertTrue("The owned content must actually be measured", measuredWidths.isNotEmpty())
                                for (spec in measuredWidths) {
                                    assertEquals("Provisional intrinsic-width passes must not reach the reader",
                                        View.MeasureSpec.EXACTLY, View.MeasureSpec.getMode(spec))
                                    assertEquals("Every pass must use the final weighted pane width",
                                        expectedWidth, View.MeasureSpec.getSize(spec))
                                }
                                assertEquals(expectedWidth, surface.width)
                                assertEquals(expectedWidth, probe.width)
                                assertEquals(expectedHeight, surface.height)
                                assertEquals(expectedHeight, probe.height)
                                if (showNotes) assertEquals(notesSize, if (landscape) notes.width else notes.height)
                            }
                        }
                    } finally { route.dispose() }
                }
            }
        }
    }

    @Test fun wordPageShowsZoomStepsAndTextViewKeepsItsReadingChoices() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            val docx = File(fixture.context.root, "zoom-page.docx")
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().context.assets.open("office/sample.docx").use { input ->
                docx.outputStream().use { output -> input.copyTo(output) }
            }
            fixture.launch()
            fixture.act { it.open(Uri.fromFile(docx)) }
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                lateinit var chrome: NativeDocumentChrome
                var collector: Job? = null
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                        activity.setContentView(route.view)
                        val root = route.view as ViewGroup
                        chrome = (0 until root.childCount).map(root::getChildAt).filterIsInstance<NativeDocumentChrome>().single()
                        collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(true) } }
                        route.bind(true)
                    }
                    await(scenario) { find(route.view, "View and zoom")?.isShown == true }
                    val initialZoom = fixture.reader.viewport.zoom
                    scenario.onActivity { assertTrue(requireNotNull(find(route.view, "View and zoom")).performClick()) }
                    await(scenario) { chrome.currentDialogContent?.let { find(it, "Zoom in") }?.isShown == true }
                    scenario.onActivity { assertTrue(requireNotNull(find(requireNotNull(chrome.currentDialogContent), "Zoom in")).performClick()) }
                    fixture.await { it.viewport.zoom > initialZoom }
                    fixture.act { it.setTextMode(true) }
                    await(scenario) { find(route.view, "Reading view")?.isShown == true }
                    scenario.onActivity { assertNull(find(route.view, "View and zoom")) }
                } finally {
                    scenario.onActivity { collector?.cancel(); route.dispose() }
                }
            }
        }
    }

    @Test fun hiddenTextReleasesVerticalRunwayAndAnInterruptedBackReleasesItsClip() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            val source = File(fixture.context.root, "route-fullscreen.md").apply {
                writeText((1..120).joinToString("\n\n") { "Reading line $it" })
            }
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(source), mimeHint = "text/markdown") }
            fixture.await { !it.loading && it.info != null }
            fixture.act { it.setTextMode(true) }
            fixture.await { it.textMode && !it.textLoading && it.text != null }
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                lateinit var text: NativeReaderTextView
                lateinit var chrome: NativeDocumentChrome
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                        activity.setContentView(route.view)
                        route.bind(true)
                        val views = nativeTestViews(route.view)
                        text = views.filterIsInstance<NativeReaderTextView>().single()
                        chrome = views.filterIsInstance<NativeDocumentChrome>().single()
                    }
                    await(scenario) { text.isShown && text.height > 0 && text.childCount > 0 }
                    scenario.onActivity {
                        val bars = Insets.of(0, 24, 0, 32)
                        val type = WindowInsetsCompat.Type.systemBars()
                        ViewCompat.dispatchApplyWindowInsets(route.view, WindowInsetsCompat.Builder()
                            .setInsets(type, bars).setInsetsIgnoringVisibility(type, bars).setVisible(type, true)
                            .build())
                    }
                    await(scenario) { text.paddingTop > 24 && text.paddingBottom > 32 }
                    scenario.onActivity { text.scrollBy(0, 1_000_000) }
                    await(scenario) { text.canScrollVertically(-1) && !text.canScrollVertically(1) }
                    var shownTop = 0
                    var shownBottom = 0
                    var viewport = Rect()
                    scenario.onActivity {
                        shownTop = text.paddingTop
                        shownBottom = text.paddingBottom
                        viewport = Rect(text.left, text.top, text.right, text.bottom)
                        val home = nativeTestViews(chrome).first { it.contentDescription == "Home" }
                        val owner = fixture.reader.documentId
                        chrome.toggleFromDocumentTap(owner)
                        assertFalse(home.isShown)
                        if (ValueAnimator.areAnimatorsEnabled()) {
                            assertTrue((0 until chrome.childCount).any { chrome.getChildAt(it).animation != null })
                        }
                        chrome.toggleFromDocumentTap(owner)
                        assertTrue(home.isShown)
                        chrome.toggleFromDocumentTap(owner)
                        assertFalse(home.isShown)
                    }
                    await(scenario) { text.paddingTop == 0 && text.paddingBottom == 0 }
                    scenario.onActivity {
                        assertEquals(viewport, Rect(text.left, text.top, text.right, text.bottom))
                        val container = text.parent as View
                        assertTrue(route.followBack(.5f))
                        val clip = requireNotNull(container.clipBounds)
                        assertEquals(container.height, clip.bottom)
                        assertEquals(container.height / 2f, clip.height().toFloat(), 1f)
                        assertEquals(0f, container.translationX, 0f)
                        assertEquals(1f, container.scaleX, 0f)
                        route.cancelBack()
                        assertTrue(route.followBack(.75f))
                        route.bind(false)
                        assertNull(container.clipBounds)
                        assertFalse(route.followBack(.5f))
                        route.bind(true)
                        chrome.toggleFromDocumentTap(fixture.reader.documentId)
                    }
                    await(scenario) {
                        val layout = requireNotNull(text.layoutManager)
                        val last = layout.findViewByPosition(requireNotNull(text.adapter).itemCount - 1)
                        text.paddingTop == shownTop && text.paddingBottom == shownBottom &&
                            !text.isLayoutRequested && !text.canScrollVertically(1) && last != null &&
                            layout.getDecoratedBottom(last) <= text.height - shownBottom
                    }
                    scenario.onActivity {
                        assertEquals(viewport, Rect(text.left, text.top, text.right, text.bottom))
                        assertNull((text.parent as View).clipBounds)
                    }
                } finally {
                    scenario.onActivity { route.dispose() }
                }
            }
        }
    }

    @Test fun recycledDrawnPageReleasesRowReferencesAndKeepsTheModelBitmapUsable() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            val source = File(fixture.context.root, "route-page-recycle.pdf")
            writeReaderPdf(source, pages = 1)
            fixture.launch(width = 720)
            fixture.act { it.open(Uri.fromFile(source)) }
            fixture.await { !it.loading && it.pageImages[0] != null }
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                lateinit var pages: NativeReaderPages
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                        activity.setContentView(route.view)
                        route.bind(true)
                        pages = nativeTestViews(route.view).filterIsInstance<NativeReaderPages>().single()
                    }
                    await(scenario) {
                        pages.layoutManager?.findViewByPosition(0)?.let { it.width > 0 && it.height > 0 } == true
                    }
                    scenario.onActivity {
                        val row = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                        val modelBitmap = requireNotNull(fixture.reader.pageImages[0]).bitmap
                        val drawn = Bitmap.createBitmap(row.width, row.height, Bitmap.Config.ARGB_8888)
                        try { row.draw(Canvas(drawn)) } finally { drawn.recycle() }
                        assertSame(modelBitmap, pages.displayedPageBitmap(0))
                        assertNotNull(pages.displayedPagePose(0))

                        val displayedBitmap = row.javaClass.getDeclaredField("displayedBitmap").apply { isAccessible = true }
                        val displayedPose = row.javaClass.getDeclaredField("displayedPose").apply { isAccessible = true }
                        val firstPixel = modelBitmap.getPixel(0, 0)
                        pages.setItemViewCacheSize(0)
                        pages.swapAdapter(null, true)

                        assertNull(row.parent)
                        assertNull(displayedBitmap.get(row))
                        assertNull(displayedPose.get(row))
                        assertSame(modelBitmap, fixture.reader.pageImages[0]?.bitmap)
                        assertFalse(modelBitmap.isRecycled)
                        assertEquals(firstPixel, modelBitmap.getPixel(0, 0))
                    }
                } finally {
                    scenario.onActivity { route.dispose() }
                }
            }
        }
    }

    @Test fun appPaperPaintsOnlyTheMountedOpeningBackdrop() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            val pdf = File(fixture.context.root, "opening-paper.pdf")
            writeReaderPdf(pdf, pages = 1)
            fixture.launch(width = 720)
            val light = AppAppearance(theme = AppTheme.LIGHT, paper = false, tint = false)
            val dark = light.copy(theme = AppTheme.DARK, paper = true)
            // Hold the real open before document metadata arrives. A later open cancels this owner.
            fun holdOpen(reader: ReaderModel) = reader.openPreparedDocument(null) { _, _ -> awaitCancellation() }
            fixture.act { it.updateAppAppearance(light); holdOpen(it) }
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                lateinit var opening: AllDocStatusViewport
                fun checkOpening(appearance: AppAppearance) {
                    lateinit var expected: Drawable
                    scenario.onActivity { activity ->
                        fixture.reader.updateAppAppearance(appearance)
                        route.bind(true)
                        assertTrue(fixture.reader.loading)
                        val progress = requireNotNull(find(route.view, "Opening document"))
                        val mounted = generateSequence(progress.parent) { it.parent }.filterIsInstance<AllDocStatusViewport>().single()
                        assertSame(opening, mounted)
                        val palette = NativeReaderTheme.palette(activity, appearance)
                        assertEquals(palette.background, (route.view.background as ColorDrawable).color)
                        expected = if (appearance.paper) ReverbDesign.appearance.backdrops.pageBackground(palette.colorScheme)
                            else ColorDrawable(palette.background)
                        val painted = opening.background
                        route.bind(true)
                        assertSame("An equal bind must retain the opening material", painted, opening.background)
                    }
                    // The recipe can publish its shader asynchronously. Compare an uncovered square
                    // of the mounted route with the same local coordinates in the shared page recipe.
                    await(scenario) {
                        if (!opening.isShown || opening.isLayoutRequested || opening.width < 40 || opening.height < 40)
                            return@await false
                        val root = route.view as ViewGroup
                        val sample = Rect(8, 8, 40, 40)
                        root.offsetDescendantRectToMyCoords(opening, sample)
                        expected.setBounds(0, 0, opening.width, opening.height)
                        val reference = openingPixels(8, 8, expected::draw)
                        (reference.any { it != reference[0] } == appearance.paper) &&
                            reference.contentEquals(openingPixels(sample.left, sample.top, root::draw))
                    }
                }
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                        activity.setContentView(route.view)
                        route.bind(true)
                        opening = nativeTestViews(route.view).filterIsInstance<AllDocStatusViewport>().single { it.isShown }
                    }
                    checkOpening(light)
                    checkOpening(light.copy(paper = true))
                    checkOpening(dark)
                    checkOpening(dark.copy(paper = false))
                    checkOpening(dark)

                    fixture.act { it.open(Uri.fromFile(pdf)) }
                    fixture.await { !it.loading && it.pageImages[0] != null }
                    scenario.onActivity {
                        route.bind(true)
                        val pages = nativeTestViews(route.view).filterIsInstance<NativeReaderPages>().single { it.isShown }
                        assertFalse(opening.isAttachedToWindow)
                        val bitmap = requireNotNull(fixture.reader.pageImages[0]).bitmap
                        val pageBackground = pages.background
                        val hiddenMaterial = opening.background
                        fixture.reader.updateAppAppearance(light.copy(paper = true))
                        route.bind(true)
                        assertSame(pageBackground, pages.background)
                        assertSame(bitmap, requireNotNull(fixture.reader.pageImages[0]).bitmap)
                        assertSame("A page bind must leave the detached opening alone", hiddenMaterial, opening.background)
                        holdOpen(fixture.reader)
                        route.bind(true)
                    }
                    checkOpening(light.copy(paper = true))
                } finally {
                    scenario.onActivity { route.dispose(); fixture.reader.cancelLoading() }
                }
            }
        }
    }

    private fun openingPixels(x: Int, y: Int, draw: (Canvas) -> Unit): IntArray {
        val patch = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        return try {
            val canvas = Canvas(patch)
            canvas.translate(-x.toFloat(), -y.toFloat())
            draw(canvas)
            IntArray(32 * 32).also { patch.getPixels(it, 0, 32, 0, 0, 32, 32) }
        } finally {
            patch.recycle()
        }
    }

    @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    @Test fun committedOpeningAndDismissedEmptyReaderExposeTheirVisibleStatus() {
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        val directory = androidx.test.platform.app.InstrumentationRegistry.getArguments()
            .getString("alldocEvidenceNonce")?.let { nonce ->
                require(nonce.matches(Regex("[0-9a-f]{32}")))
                File(instrumentation.targetContext.cacheDir, "reader-status-$nonce").also { check(it.mkdir()) }
            }
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            val captureRows = org.json.JSONArray()
            val releaseOpen = kotlinx.coroutines.CompletableDeferred<Unit>()
            checkOwnedPdfWindowFixtureAdmission()
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                lateinit var root: View
                lateinit var owner: ReaderTestActivity
                var expectedEpoch = -1L
                val expectedError = "Owned empty-reader fixture"
                data class Frame(val window: Rect, val label: Rect, val epoch: Long, val glyphs: List<Rect>,
                    val backingX: Int, val ink: Int)
                fun bounds(v: View): Rect {
                    val p = IntArray(2).also(v::getLocationInWindow)
                    return Rect(p[0], p[1], p[0] + v.width, p[1] + v.height)
                }
                fun capture(opening: Boolean) {
                    val caption = if (opening) "Opening document…" else "No document open"
                    val phase = if (opening) "opening" else "empty"
                    val deadline = SystemClock.uptimeMillis() + 5_000
                    fun stamp(): Frame? {
                        val reader = fixture.reader
                        if (reader.documentId != expectedEpoch || !reader.readerVisible || reader.loading != opening || reader.info != null ||
                            reader.error != null || !root.hasWindowFocus()) return null
                        val label = nativeTestViews(route.view).filterIsInstance<TextView>()
                            .singleOrNull { it.isShown && it.text.toString() == caption } ?: return null
                        val progress = find(route.view, "Opening document")
                        if ((progress?.isShown == true) != opening || label.isLayoutRequested) return null
                        val local = Rect()
                        if (!label.getLocalVisibleRect(local) || local != Rect(0, 0, label.width, label.height)) return null
                        val layout = label.layout ?: return null
                        if (layout.text.toString() != caption || layout.lineCount != 1 ||
                            layout.getLineStart(0) != 0 || layout.getLineEnd(0) != caption.length ||
                            layout.getEllipsisCount(0) != 0) return null
                        val box = bounds(label)
                        val x = box.left + label.compoundPaddingLeft - label.scrollX
                        val y = box.top + label.baseline - layout.getLineBaseline(0) - label.scrollY
                        val glyphs = caption.indices.filter { !caption[it].isWhitespace() }.map { index ->
                            // The two exact captions use LTR Latin text. Adjacent character advances
                            // define separate cells in the actual painted line, including the ellipsis.
                            val left = kotlin.math.ceil(layout.getPrimaryHorizontal(index).toDouble()).toInt()
                            val right = kotlin.math.floor(layout.getPrimaryHorizontal(index + 1).toDouble()).toInt()
                            Rect(x + left, y + layout.getLineTop(0), x + right, y + layout.getLineBottom(0))
                        }
                        val backingX = box.left + label.compoundPaddingLeft / 2
                        if (glyphs.any { it.width() < 2 || it.isEmpty || !box.contains(it) || backingX >= it.left } ||
                            !bounds(root).contains(box)) return null
                        return Frame(bounds(root), box, reader.documentId, glyphs, backingX, label.currentTextColor)
                    }
                    var committed: Frame? = null
                    val pixels = copyOwnedCommittedWindow(scenario, root, phase, Frame::window, deadline, {
                        it.verifyTestDisplay()
                        assertSame(owner, it)
                    }, captureWindow = { it.window }) { stamp()?.also { committed = it } }
                    try {
                        val frame = requireNotNull(committed)
                        scenario.onActivity {
                            assertEquals(frame, stamp())
                            val visibleViews = nativeTestViews(route.view).filter { it.isShown }.toList()
                            val label = visibleViews.filterIsInstance<TextView>().single { it.text.toString() == caption }
                            assertEquals("The caption is an accessibility status only when the reader is empty",
                                !opening, label.isImportantForAccessibility)
                            val views = visibleViews.filter { it.isImportantForAccessibility }
                            val status = if (opening) views.single { it.contentDescription?.toString() == "Opening document" }
                                else label
                            val expectedScreen = if (opening) bounds(status) else Rect(frame.label)
                            val screen = IntArray(2).also(root::getLocationOnScreen)
                            expectedScreen.offset(screen[0] - frame.window.left, screen[1] - frame.window.top)
                            val node = requireNotNull(status.createAccessibilityNodeInfo()) {
                                "$phase status has no accessibility node"
                            }
                            try {
                                if (opening) {
                                    assertEquals("Opening document", node.contentDescription?.toString())
                                    assertEquals("android.widget.ProgressBar", node.className?.toString())
                                    assertNull("Opening progress is indeterminate", node.rangeInfo)
                                } else {
                                    assertEquals(caption, node.text?.toString())
                                }
                                assertTrue(node.isVisibleToUser)
                                assertEquals(expectedScreen, Rect().also(node::getBoundsInScreen))
                            } finally { @Suppress("DEPRECATION") node.recycle() }
                            fun controlCount(name: String, actionable: Boolean) = views.count { v ->
                                val info = v.createAccessibilityNodeInfo() ?: return@count false
                                try {
                                    info.isVisibleToUser && (info.contentDescription?.toString() == name ||
                                        info.text?.toString() == name) && (!actionable || info.isClickable && info.isEnabled)
                                } finally { @Suppress("DEPRECATION") info.recycle() }
                            }
                            assertEquals(if (opening) 0 else 1, controlCount(caption, false))
                            assertEquals(if (opening) 1 else 0, controlCount("Opening document", false))
                            assertEquals(if (opening) 1 else 0, controlCount("Cancel", true))
                        }
                        val box = Rect(frame.label).apply { offset(-frame.window.left, -frame.window.top) }
                        fun luminance(rgb: Int) = (54 * android.graphics.Color.red(rgb) +
                            183 * android.graphics.Color.green(rgb) + 19 * android.graphics.Color.blue(rgb)) / 256
                        val ink = luminance(frame.ink)
                        val backingX = frame.backingX - frame.window.left
                        for ((index, glyph) in frame.glyphs.withIndex()) {
                            val cell = Rect(glyph).apply { offset(-frame.window.left, -frame.window.top) }
                            val inkColumns = mutableSetOf<Int>()
                            val inkRows = mutableSetOf<Int>()
                            var count = 0
                            for (y in cell.top until cell.bottom) {
                                val backing = luminance(pixels.getPixel(backingX, y))
                                for (x in cell.left until cell.right) {
                                    val sample = luminance(pixels.getPixel(x, y))
                                    if (kotlin.math.abs(sample - backing) >= 48 &&
                                        kotlin.math.abs(sample - ink) < kotlin.math.abs(sample - backing)) {
                                        count++
                                        inkColumns.add(x)
                                        inkRows.add(y)
                                    }
                                }
                            }
                            assertTrue("$phase glyph cell $index lacks committed foreground ink",
                                count >= 4 && inkColumns.size >= 2 && inkRows.size >= 2)
                        }
                        scenario.onActivity { assertEquals(frame, stamp()) }
                        if (directory != null) {
                            val file = File(directory, "$phase.png")
                            check(file.createNewFile())
                            file.outputStream().use { check(pixels.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                            val digest = java.security.MessageDigest.getInstance("SHA-256")
                            file.inputStream().buffered().use { input ->
                                val buffer = ByteArray(8192)
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    digest.update(buffer, 0, count)
                                }
                            }
                            captureRows.put(org.json.JSONObject().put("phase", phase).put("filename", file.name)
                                .put("bytes", file.length()).put("sha256", digest.digest().joinToString("") { "%02x".format(it) })
                                .put("width", pixels.width).put("height", pixels.height).put("epoch", frame.epoch)
                                .put("caption", caption).put("labelBoundsInBitmap", box.flattenToString()))
                        }
                    } finally { pixels.recycle() }
                }
                try {
                    scenario.onActivity { activity ->
                        owner = activity
                        root = activity.window.decorView
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                        activity.setContentView(route.view)
                        fixture.reader.openPreparedDocument(null) { _, _ ->
                            releaseOpen.await()
                            throw java.io.IOException(expectedError)
                        }
                        expectedEpoch = fixture.reader.documentId
                        route.bind(true)
                    }
                    capture(true)
                    releaseOpen.complete(Unit)
                    fixture.await(allowError = true) { !it.loading && it.error != null }
                    scenario.onActivity {
                        val reader = fixture.reader
                        assertEquals(expectedEpoch, reader.documentId)
                        assertEquals(expectedError, reader.error)
                        reader.dismissError(expectedEpoch, expectedError)
                        assertEquals(expectedEpoch, reader.documentId)
                        assertNull(reader.error)
                        route.bind(true)
                    }
                    capture(false)
                } finally {
                    releaseOpen.cancel()
                    scenario.onActivity { route.dispose() }
                }
            }
            if (directory != null) {
                check(captureRows.length() == 2)
                File(directory, "captures.json").writeText(org.json.JSONObject()
                    .put("nonce", directory.name.removePrefix("reader-status-"))
                    .put("selector", "NativeReaderDocumentRouteTest#committedOpeningAndDismissedEmptyReaderExposeTheirVisibleStatus")
                    .put("captures", captureRows).toString())
            }
        }
    }

    @Test fun failedOpeningStopsProgressAfterDismissalAndNextOpenRecovers() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            val missing = File(fixture.context.root, "route-missing.md")
            assertFalse(missing.exists())
            val readable = File(fixture.context.root, "route-after-failure.md").apply {
                writeText("# Readable after the opening failure\n")
            }
            fixture.launch(width = 0)
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                lateinit var progress: View
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                        activity.setContentView(route.view)
                        fixture.reader.open(Uri.fromFile(missing), mimeHint = "text/markdown")
                        assertTrue(fixture.reader.loading)
                        route.bind(true)
                        progress = requireNotNull(find(route.view, "Opening document"))
                        assertEquals(View.VISIBLE, progress.visibility)
                    }
                    fixture.await(allowError = true) { !it.loading && it.error != null }
                    scenario.onActivity {
                        val reader = fixture.reader
                        assertTrue("The failed document route remains mounted", reader.readerVisible)
                        assertNull(reader.info)
                        route.bind(false)
                        assertEquals("A completed failure must stop the opening indicator", View.GONE, progress.visibility)
                        reader.dismissError(reader.documentId, requireNotNull(reader.error))
                        route.bind(true)
                        assertNull(reader.error)
                        assertTrue(route.view.containsText("No document open"))
                        assertEquals("Dismissing the failure cannot restore a stale loader", View.GONE, progress.visibility)
                        assertFalse(progress.isShown)
                        reader.open(Uri.fromFile(readable), mimeHint = "text/markdown")
                        assertTrue(reader.loading)
                        route.bind(true)
                        assertEquals("A new open restores its loading indicator", View.VISIBLE, progress.visibility)
                    }
                    fixture.await { !it.loading && it.info != null }
                    scenario.onActivity {
                        route.bind(true)
                        assertEquals(readable.name, fixture.reader.currentTitle)
                        assertEquals(View.GONE, progress.visibility)
                        assertFalse("The ready document has no opening indicator", progress.isShown)
                    }
                } finally {
                    scenario.onActivity { route.dispose() }
                }
            }
        }
    }

    @Test fun findRestoresQueryAndReactivatesAfterBackgrounding() =
        ReaderPersistenceTest().Fixture().use { fixture ->
            val source = File(fixture.context.root, "route-find.tex").apply {
                writeText("\\section{Route Find}\none RouteNeedle\ntwo RouteNeedle\n")
            }
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(source), mimeHint = "application/x-tex") }
            fixture.await { !it.loading && it.info?.windowedText == true }
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                var collector: Job? = null
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                        activity.setContentView(route.view)
                        collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(true) } }
                        route.bind(true)
                        requireNotNull(find(route.view, "Find")).performClick()
                        (requireNotNull(find(route.view, "Find in document")) as EditText).setText("RouteNeedle")
                    }
                    await(scenario) { route.view.containsText("1 / 2") }
                    scenario.moveToState(Lifecycle.State.CREATED)
                    scenario.moveToState(Lifecycle.State.RESUMED)
                    await(scenario) { route.view.containsText("1 / 2") }
                    val saved = Bundle()
                    scenario.onActivity { activity ->
                        route.saveState(saved)
                        route.dispose()
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                        route.restoreState(saved)
                        activity.setContentView(route.view)
                        route.bind(true)
                    }
                    await(scenario) {
                        (find(route.view, "Find in document") as? EditText)?.text?.toString() == "RouteNeedle" &&
                            route.view.containsText("1 / 2")
                    }
                    scenario.onActivity { assertTrue(route.handleBack()) }
                    await(scenario) { find(route.view, "Find in document")?.isShown != true }
                } finally {
                    scenario.onActivity { collector?.cancel(); route.dispose() }
                }
            }
        }

    private fun find(view: View, description: String): View? {
        if (view.contentDescription == description) return view
        if (view is ViewGroup) for (index in 0 until view.childCount) {
            find(view.getChildAt(index), description)?.let { return it }
        }
        return null
    }

    private fun View.containsText(value: String): Boolean {
        if (this is TextView && text.toString() == value && isShown) return true
        if (this is ViewGroup) for (index in 0 until childCount) if (getChildAt(index).containsText(value)) return true
        return false
    }

    private fun await(scenario: ActivityScenario<ReaderTestActivity>, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (true) {
            var ready = false
            scenario.onActivity { ready = condition() }
            if (ready) return
            assertTrue("Timed out waiting for document route", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(25)
        }
    }
}
