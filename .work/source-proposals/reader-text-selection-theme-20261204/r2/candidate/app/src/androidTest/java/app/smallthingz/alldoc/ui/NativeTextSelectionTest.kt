package app.smallthingz.alldoc.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.graphics.PointF
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.os.SystemClock
import android.text.Spanned
import android.text.TextPaint
import android.text.style.StyleSpan
import android.text.style.LineBackgroundSpan
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.Drawable
import androidx.core.view.doOnLayout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import smallthingz.ui.controls.ControlPalette
import smallthingz.ui.graphics.NoiseDrawable
import android.graphics.Typeface
import androidx.core.graphics.ColorUtils
import smallthingz.ui.alldoc.allDocSelectionTextColor
import android.text.SpannableString
import android.text.style.BackgroundColorSpan
import android.text.style.ReplacementSpan
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.core.MarkdownDiagram
import app.smallthingz.alldoc.engine.NativeDiagramRenderSession
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.PageTextScope
import app.smallthingz.alldoc.engine.TextBox
import app.smallthingz.alldoc.core.MarkdownTextProjection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import smallthingz.ui.components.NativeText
import smallthingz.ui.components.NativeTextStyle
import org.junit.Assert.*
import org.junit.Test

class NativeTextSelectionTest {
    @Test fun scrolledRowGrainMatchesNativeSelectionCoverageAndDrawsRichContentOnce() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val placed = CountDownLatch(1)
        val noiseReady = CountDownLatch(1)
        var observer: NoiseDrawable? = null
        var probe: Bitmap? = null
        lateinit var host: FrameLayout
        lateinit var row: ReaderSelectionText
        lateinit var nativeMask: NativeText
        lateinit var grained: ControlPalette
        lateinit var flat: ControlPalette
        var nativeDraws = 0
        class CountNativeLines : LineBackgroundSpan {
            override fun drawBackground(canvas: Canvas, paint: Paint, left: Int, right: Int,
                top: Int, baseline: Int, bottom: Int, text: CharSequence, start: Int, end: Int, lineNumber: Int) {
                nativeDraws++
            }
        }
        launchReaderTestActivity().use { scenario ->
            var primary: Throwable? = null
            try {
                scenario.onActivity { activity ->
                    activity.verifyTestDisplay()
                    val controls = NativeControlStyle(NativeReaderTheme.palette(activity,
                        app.smallthingz.alldoc.state.AppAppearance(app.smallthingz.alldoc.state.AppTheme.DARK,
                            paper = false, tint = false))).palette
                    grained = controls.copy(selection = 0xffb2ebf2.toInt(), content = Color.BLACK)
                    // Same colors, explicitly no preset: a native-content reference, not a product bind.
                    flat = ControlPalette(grained.surface, grained.raised, grained.content, grained.muted,
                        grained.accent, grained.onAccent, grained.selection, grained.outline)
                    val style = NativeTextStyle(16f, 24f)
                    val value = "gggggggg abcdefghijklmnop\ngggggggg ABCDEFGHIJKLMNOP\nlast line"
                    val first = 9
                    val last = value.indexOf('\n') + 17
                    fun styled(mask: Boolean) = SpannableString(value).apply {
                        setSpan(StyleSpan(Typeface.BOLD), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        setSpan(BackgroundColorSpan(if (mask) Color.WHITE else flat.selection), first, last,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        if (!mask) setSpan(CountNativeLines(), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    row = ReaderSelectionText(activity, flat, style).apply {
                        includeFontPadding = false
                        setPadding(context.readerDp(20), context.readerDp(12), context.readerDp(20), context.readerDp(12))
                        text = styled(false)
                        bindSelectionPalette(flat)
                        setSelectionGrainRange(first, last)
                    }
                    nativeMask = NativeText(activity, flat.copy(content = Color.TRANSPARENT), style).apply {
                        includeFontPadding = false
                        setPadding(row.paddingLeft, row.paddingTop, row.paddingRight, row.paddingBottom)
                        text = styled(true)
                        visibility = View.INVISIBLE
                    }
                    host = FrameLayout(activity).apply {
                        addView(row, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                        addView(nativeMask, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                        doOnLayout { placed.countDown() }
                    }
                    activity.setContentView(FrameLayout(activity).apply {
                        addView(host, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, activity.readerDp(128)))
                    })
                    // Observe the production shader through its public Drawable, with no internal
                    // UI friendship, fake texture, sleeps or production hook.
                    val sample = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).also { probe = it }
                    val noise = NoiseDrawable().apply { setBounds(0, 0, 64, 64) }.also { observer = it }
                    fun sampleReady() {
                        sample.eraseColor(Color.TRANSPARENT)
                        noise.draw(Canvas(sample))
                        val pixels = IntArray(64 * 64)
                        sample.getPixels(pixels, 0, 64, 0, 0, 64, 64)
                        if (pixels.any { Color.alpha(it) != 0 }) noiseReady.countDown()
                    }
                    noise.callback = object : Drawable.Callback {
                        override fun invalidateDrawable(who: Drawable) = sampleReady()
                        override fun scheduleDrawable(who: Drawable, what: Runnable, at: Long) = Unit
                        override fun unscheduleDrawable(who: Drawable, what: Runnable) = Unit
                    }
                    sampleReady()
                }
                assertTrue("Actual mounted rows did not lay out", placed.await(5, TimeUnit.SECONDS))
                assertTrue("The real shared shader did not become ready", noiseReady.await(5, TimeUnit.SECONDS))
                scenario.onActivity { activity ->
                    activity.verifyTestDisplay()
                    assertTrue(row.isAttachedToWindow && nativeMask.isAttachedToWindow)
                    assertTrue(host.width > 0 && host.height > 0)
                    assertEquals(row.width, nativeMask.width); assertEquals(row.height, nativeMask.height)
                    assertEquals(row.layout.lineCount, nativeMask.layout.lineCount)
                    for (line in 0 until row.layout.lineCount) {
                        assertEquals(row.layout.getLineStart(line), nativeMask.layout.getLineStart(line))
                        assertEquals(row.layout.getLineEnd(line), nativeMask.layout.getLineEnd(line))
                    }
                    val source = row.text
                    val spans = (source as Spanned).getSpans(0, source.length, Any::class.java).toList()
                    fun frame(mask: Boolean): Pair<IntArray, Int> {
                        row.visibility = if (mask) View.INVISIBLE else View.VISIBLE
                        nativeMask.visibility = if (mask) View.VISIBLE else View.INVISIBLE
                        val before = nativeDraws
                        val bitmap = Bitmap.createBitmap(host.width, host.height, Bitmap.Config.ARGB_8888)
                        val pixels = try {
                            // Real parent drawChild supplies the own-scroll transform once.
                            host.draw(Canvas(bitmap))
                            IntArray(host.width * host.height).also {
                                bitmap.getPixels(it, 0, host.width, 0, 0, host.width, host.height)
                            }
                        } finally { bitmap.recycle() }
                        return pixels to (nativeDraws - before)
                    }
                    val dx = activity.readerDp(9)
                    val dy = activity.readerDp(12)
                    for ((x, y) in listOf(dx to 0, 0 to dy, dx to dy)) {
                        row.scrollTo(x, y); nativeMask.scrollTo(x, y)
                        assertEquals(x, row.scrollX); assertEquals(y, row.scrollY)
                        assertTrue("Each case exercises nonzero own-scroll", row.scrollX != 0 || row.scrollY != 0)
                        val coverage = frame(true).first
                        assertTrue("The native selected coverage must be visible", coverage.any { Color.alpha(it) != 0 })
                        row.bindSelectionPalette(flat)
                        val plain = frame(false)
                        assertTrue("Count actual native rich-text line callbacks", plain.second > 0)
                        row.bindSelectionPalette(grained)
                        val textured = frame(false)
                        assertEquals(x, row.scrollX); assertEquals(y, row.scrollY)
                        assertEquals(x, nativeMask.scrollX); assertEquals(y, nativeMask.scrollY)
                        assertEquals("Native rich content is drawn once, not replayed", plain.second, textured.second)
                        assertTrue("The ready real grain must reach visible selected ink", plain.first.indices.any { plain.first[it] != textured.first[it] })
                        for (i in coverage.indices) {
                            assertEquals("Native alpha changed at $i scroll=$x,$y", Color.alpha(plain.first[i]), Color.alpha(textured.first[i]))
                            if (Color.alpha(coverage[i]) == 0)
                                assertEquals("Grain escaped native selected coverage at $i scroll=$x,$y", plain.first[i], textured.first[i])
                        }
                        assertSame(source, row.text)
                        assertEquals(spans, (row.text as Spanned).getSpans(0, row.text.length, Any::class.java).toList())
                    }
                }
            } catch (failure: Throwable) {
                primary = failure
                throw failure
            } finally {
                try {
                    scenario.onActivity { activity ->
                        observer?.callback = null
                        probe?.recycle()
                        activity.setContentView(FrameLayout(activity))
                    }
                } catch (cleanup: Throwable) {
                    val failure = primary
                    if (failure == null) throw cleanup
                    if (cleanup !== failure) failure.addSuppressed(cleanup)
                }
            }
        }
    }

    @Test fun currentAndReboundTextSelectionUsesAppRolesWithoutReplacingStyledSource() {
        MountedRows().use { h ->
            h.ui { activity ->
                val row = h.row(0)
                val bold = StyleSpan(Typeface.BOLD)
                val styled = SpannableString(row.text).apply {
                    setSpan(bold, 1, 4, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                row.setText(styled, TextView.BufferType.SPANNABLE)
                h.selection.bindRow(row, 0, styled.length)
                val text = row.text as Spanned
                val geometry = (0 until row.layout.lineCount).map { row.layout.getLineEnd(it) }
                val initial = nativeSystemControlPalette(activity)
                val cyan = initial.copy(selection = 0xffb2ebf2.toInt(), content = 0xff00363d.toInt())
                val dark = initial.copy(selection = 0xff004d40.toInt(), content = 0xff004d40.toInt())
                h.selection.applyAppPalette(cyan)
                h.selectFirst(0, 5)
                fun highlight(): BackgroundColorSpan = (row.text as Spanned)
                    .getSpans(0, row.text.length, BackgroundColorSpan::class.java).single()
                fun assertRoles(palette: smallthingz.ui.controls.ControlPalette) {
                    val span = highlight()
                    assertEquals("The fill is the app selection role, never a fixed blue", palette.selection, span.backgroundColor)
                    val paint = TextPaint(row.paint)
                    span.updateDrawState(paint)
                    assertEquals(allDocSelectionTextColor(palette), paint.color)
                    assertTrue("Opaque selected ink must remain readable", ColorUtils.calculateContrast(paint.color, palette.selection) >= 4.5)
                    assertSame("Do not replace caller text when repainting", text, row.text)
                    assertEquals(1, text.getSpanStart(bold)); assertEquals(4, text.getSpanEnd(bold))
                    assertEquals(geometry, (0 until row.layout.lineCount).map { row.layout.getLineEnd(it) })
                    h.assertRange(0, 5)
                }
                assertRoles(cyan)
                h.selection.applyAppPalette(dark)
                assertRoles(dark)
                val unchanged = highlight()
                h.selection.applyAppPalette(dark)
                assertSame("An equal palette is a no-op", unchanged, highlight())
                h.bind(0)
                assertEquals("A future/recycled binding inherits the current role", dark.selection, highlight().backgroundColor)
                h.assertRange(0, 5)
                h.requestFirst(0, 0)
                h.assertClear()
            }
        }
    }

    @Test fun textSelectionColorsSurviveDocumentPaperAndTextZoomChanges() {
        MountedRows().use { h ->
            lateinit var expected: Pair<Int, Int>
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            var document = app.smallthingz.alldoc.theme.ThemeSettings(paper = false, paperRoughness = 0)
            var zoom = 1f
            try {
                h.ui { activity ->
                    h.selection.useDiagramSession(scope, zoom = { zoom }, appearance = { document }) { null }
                    val palette = nativeSystemControlPalette(activity).copy(selection = 0xffb2ebf2.toInt())
                    h.selection.applyAppPalette(palette)
                    h.selectFirst(0, 5)
                    val span = (h.row(0).text as Spanned).getSpans(0, h.row(0).text.length, BackgroundColorSpan::class.java).single()
                    val paint = TextPaint(h.row(0).paint).also(span::updateDrawState)
                    expected = span.backgroundColor to paint.color
                    // Change both document-paper inputs and real row typography, retaining app roles.
                    document = document.copy(paper = true, paperRoughness = 100)
                    zoom = 2f
                    (h.row(0) as ReaderSelectionText).applyStyle(NativeTextStyle(32f, 48f))
                    // App paper is a separate backdrop axis, independent of foreground grain too.
                    val appearance = app.smallthingz.alldoc.state.AppAppearance(paper = true)
                    val paper = NativeControlStyle(NativeReaderTheme.palette(activity, appearance)).palette
                    val flat = NativeControlStyle(NativeReaderTheme.palette(activity, appearance.copy(paper = false))).palette
                    assertEquals(paper, flat)
                }
                h.awaitRows()
                h.ui {
                    h.bind(0)
                    val row = h.row(0)
                    val span = (row.text as Spanned).getSpans(0, row.text.length, BackgroundColorSpan::class.java).single()
                    val paint = TextPaint(row.paint).also(span::updateDrawState)
                    assertEquals("Zoom and page texture do not resample selection colors", expected, span.backgroundColor to paint.color)
                    h.assertRange(0, 5)
                }
            } finally { scope.cancel() }
        }
    }

    @Test fun appPaletteRebindPreservesSelectionAndReachesCurrentAndFutureImagesOnce() {
        MountedRows().use { h ->
            h.ui { activity ->
                class PaletteImage : MarkdownLabelImage(activity) {
                    var invalidations = 0
                    override fun invalidate() { invalidations++; super.invalidate() }
                }
                val first = PaletteImage()
                val later = PaletteImage()
                val bitmap = android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(0xffe1d2c3.toInt())
                first.setImageBitmap(bitmap)
                val raster = first.drawable
                val initial = nativeSystemControlPalette(activity)
                val green = initial.copy(accent = 0xff087f23.toInt())
                val purple = initial.copy(accent = 0xff8a136e.toInt())
                try {
                    h.selectFirst(0, 5)
                    h.selection.bindImage(first, 100)
                    val before = first.invalidations
                    h.selection.applyAppPalette(green)
                    assertTrue("Existing images receive app appearance changes", first.invalidations > before)
                    val rebound = first.invalidations
                    first.applyAppPalette(green)
                    h.selection.applyAppPalette(green)
                    assertEquals("Unchanged palettes must not repaint", rebound, first.invalidations)

                    h.selection.bindImage(later, 200)
                    val bound = later.invalidations
                    later.applyAppPalette(green)
                    assertEquals("New images inherit the latest palette", bound, later.invalidations)
                    h.selection.applyAppPalette(purple)
                    assertTrue(first.invalidations > rebound)
                    assertTrue(later.invalidations > bound)
                    val changed = first.invalidations to later.invalidations
                    first.applyAppPalette(purple); later.applyAppPalette(purple)
                    assertEquals(changed, first.invalidations to later.invalidations)
                    h.assertRange(0, 5)
                    assertSame("Palette binding retains the bitmap drawable", raster, first.drawable)
                    assertEquals(0xffe1d2c3.toInt(), bitmap.getPixel(4, 4))
                } finally {
                    h.selection.unbindImage(first); h.selection.unbindImage(later)
                    first.setImageDrawable(null)
                    bitmap.recycle()
                }
            }
        }
    }

    @Test fun markdownRasterWidthUsesNaturalSizeZoomAndRoundedHeightBudget() {
        val view = MarkdownDiagramViewport(1000, density = 2f, zoom = 1.5f)
        assertEquals(360, view.rasterWidth(120f, 60f))
        assertEquals(1440, view.rasterWidth(800f, 80f))
        // At this ratio flooring sqrt(pixel budget / ratio) still exceeds the budget after height rounding.
        assertEquals(800, view.rasterWidth(1000f, 3117.201f))
        assertEquals(409, view.copy(zoom = 4f).rasterWidth(100f, 2000f))
    }

    @Test fun repeatedAccessibleCopySharesOnePendingRequestUntilTheRangeIsReplaced() {
        MountedRows().use { h ->
            val raw = "graph LR; id[Done]"
            h.ui { h.replace(75, "Before", "After", "\n\n$raw\n\n") }
            h.awaitRows()
            h.ui { activity ->
                // Dispatchers.Main queues the IO launch until this input dispatch returns.
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
                NativeDiagramRenderSession(activity).use { session ->
                    var requests = 0
                    h.selection.useDiagramSession(scope) { key ->
                        assertEquals(75L, key)
                        requests++
                        session
                    }
                    try {
                        h.selection.updateDiagrams(listOf(MarkdownDiagram(8, 8 + raw.length, "mermaid", raw)))
                        h.selectAll()
                        repeat(2) { assertTrue(h.row(1).performAccessibilityAction(AccessibilityNodeInfo.ACTION_COPY, null)) }
                        assertEquals(1, requests)
                        h.selectFirst(0, 3)
                        val image = MarkdownLabelImage(activity)
                        val box = TextBox(0, 4, .1f, .1f, .9f, .9f)
                        val partial = PageText("Done", listOf(box), complete = false,
                            glyphs = listOf(box), scope = PageTextScope.RENDERED_LABELS)
                        image.labelPage = partial
                        h.selection.bindImage(image, 8)
                        h.selection.imageReady(image, partial)
                        h.selectAll()
                        assertEquals("Done", image.documentRange?.text)
                        h.selection.unbindImage(image)
                        // A known partial cached from a previously visible occurrence also needs a whole-fence probe.
                        assertTrue(h.row(1).performAccessibilityAction(AccessibilityNodeInfo.ACTION_COPY, null))
                        assertEquals(2, requests)
                    } finally {
                        h.selection.retireInteraction()
                        scope.cancel()
                    }
                }
            }
        }
    }

    @Test fun replacingRasterReceiptRetiresOffsetsOnlyWhenTheLogicalProjectionChanges() {
        MountedRows().use { h ->
            val raw = "flowchart LR; A --> B"
            h.ui { h.replace(94, raw, "After", "\n\n") }
            h.awaitRows()
            h.ui { activity ->
                val selection = h.selection
                selection.updateDiagrams(listOf(MarkdownDiagram(0, raw.length, "mermaid", raw)))
                selection.unbindRow(h.row(0))
                val image = MarkdownLabelImage(activity)
                val host = h.list.parent as FrameLayout
                host.addView(image, FrameLayout.LayoutParams(80, 80))
                fun page(text: String, left: Float): PageText {
                    val boxes = text.indices.filter { text[it] != '\n' }.map {
                        TextBox(it, it+1, left, (it+.1f)/12f, left+.2f, (it+.9f)/12f, false)
                    }
                    return PageText(text, boxes, complete = text != "Done", glyphs = boxes, scope = PageTextScope.RENDERED_LABELS)
                }
                try {
                    for ((before, after) in listOf("Done" to "x2\nx2\nDone", "x2\nx2\nDone" to "Done")) {
                        val old = page(before, .1f)
                        image.labelPage = old
                        selection.bindImage(image, 0)
                        image.accept(requireNotNull(nativePageRangeSelection(0, old, PointF(.1f, .04f), PointF(.3f, .12f))), null)
                        assertTrue(selection.hasSelection())
                        // Remove the cached receipt exactly as a new ordinary image publication does.
                        image.labelPage = null
                        selection.imageRasterReady(image)
                        val repositioned = page(before, .4f)
                        image.labelPage = repositioned
                        selection.imageReady(image, repositioned)
                        assertTrue(selection.hasSelection())
                        image.labelPage = null
                        selection.imageRasterReady(image)
                        val next = page(after, .4f)
                        image.labelPage = next
                        selection.imageReady(image, next)
                        assertFalse(selection.hasSelection())
                        assertNull(image.documentRange)
                    }
                } finally { selection.unbindImage(image); host.removeView(image) }
            }
        }
    }

    @Test fun partialRenderedEndpointExtendsIntoProseAndSurvivesImageRecycling() {
        MountedRows().use { h ->
            val raw = "graph LR; id[Done]"
            h.ui { h.replace(92, raw, "After", "\n\n") }
            h.awaitRows()
            h.ui { activity ->
                val selection = h.selection
                selection.updateDiagrams(listOf(MarkdownDiagram(0, raw.length, "mermaid", raw)))
                selection.unbindRow(h.row(0))
                val image = MarkdownLabelImage(activity)
                val host = h.list.parent as FrameLayout
                host.addView(image, FrameLayout.LayoutParams(80, 80))
                val box = TextBox(0, 4, 0.1f, 0.1f, 0.9f, 0.9f)
                val page = PageText("Done", listOf(box), complete = false, glyphs = listOf(box), scope = PageTextScope.RENDERED_LABELS)
                try {
                    image.labelPage = page
                    selection.bindImage(image, 0)
                    image.accept(requireNotNull(nativePageWordSelection(0, page, PointF(.5f, .5f))), null)
                    assertEquals("Done", image.documentRange?.text)
                    val after = h.row(1)
                    assertTrue(after.performAccessibilityAction(h.action(after, "Extend selection to end of this text"), null))
                    selection.unbindImage(image)
                    assertNull(image.documentRange)
                    h.copyExpected("Done\n\nAfter", after)
                    selection.updateSource(93, "Replacement")
                    selection.imageReady(image, page)
                    assertFalse(selection.hasSelection())
                } finally { host.removeView(image) }
            }
        }
    }

    @Test fun customAccessibilityExtendAcrossSplitClusterCopiesTheWholeCanonicalCluster() {
        val cluster = "a" + "\u0301".repeat(MAX_TEXT_CHUNK * 2)
        val source = "North $cluster South"
        val clusterStart = 6
        val clusterEnd = clusterStart + cluster.length
        var offset = 0
        val rows = splitText(source).map { text -> RowSpec(offset, text).also { offset += text.length } }
        assertEquals(source, rows.joinToString("") { it.text })
        val internalEnds = rows.filter { it.start + it.text.length in (clusterStart + 1) until clusterEnd }
        assertTrue("Use actual splitText boundaries inside the oversized cluster", internalEnds.isNotEmpty())
        MountedRows().use { h ->
            for ((ordinal, edgeRow) in internalEnds.withIndex()) {
                val mounted = listOf(rows.first(), edgeRow).distinct()
                h.ui { h.replaceSourceRows(800L + ordinal, source, mounted) }
                h.awaitRows()
                h.ui {
                    val start = h.row(0)
                    val end = h.row(mounted.indexOf(edgeRow))
                    assertTrue(start.performAccessibilityAction(h.action(start, "Start selection here"), null))
                    assertTrue(h.selection.hasAnchor())
                    assertFalse("Start stays a caret, not a selected cluster", h.selection.hasSelection())
                    assertTrue(end.performAccessibilityAction(h.action(end, "Extend selection to end of this text"), null))
                    h.assertRange(0, clusterEnd)
                    h.copyExpected("North $cluster", end)
                }
            }
        }
    }

    @Test fun customAccessibilityStartInsideSplitClusterAndBackwardExtendKeepWholeEndpoints() {
        val cluster = "a" + "\u0301".repeat(MAX_TEXT_CHUNK * 2)
        val source = "North $cluster South"
        val first = 6
        val last = first + cluster.length
        var offset = 0
        val rows = splitText(source).map { text -> RowSpec(offset, text).also { offset += text.length } }
        val inside = rows.first { it.start in (first + 1) until last && it.start + it.text.length < last }
        val mounted = listOf(inside, rows.last()).distinct()
        MountedRows().use { h ->
            h.ui { h.replaceSourceRows(820, source, mounted) }
            h.awaitRows()
            h.ui {
                val middle = h.row(0)
                val tail = h.row(mounted.lastIndex)
                assertTrue(middle.performAccessibilityAction(h.action(middle, "Start selection here"), null))
                assertTrue(h.selection.hasAnchor())
                h.assertRange(first, first)
                assertTrue(tail.performAccessibilityAction(h.action(tail, "Extend selection to end of this text"), null))
                h.assertRange(first, source.length)
                h.copyExpected("$cluster South", tail)

                // Seed an end caret through the already grapheme-safe standard action;
                // the custom Extend must snap backwards without exchanging anchor/focus.
                val end = rows.last().text.length
                val caret = Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, end)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end)
                }
                assertTrue(tail.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, caret))
                h.assertRange(source.length, source.length)
                assertTrue(middle.performAccessibilityAction(h.action(middle, "Extend selection to end of this text"), null))
                h.assertRange(first, source.length)
                h.copyExpected("$cluster South", middle)
                assertTrue(tail.performAccessibilityAction(h.action(tail, "Extend selection to end of this text"), null))
                h.assertRange(source.length, source.length)
                assertTrue("Backward extension kept its original end anchor", h.selection.hasAnchor())
            }
        }
    }

    @Test fun preparedSelectionMapsRejectMissingForeignAndRetiredSources() {
        val prepared = NativeSelectionText("North 👍🏽 South")
        val foreign = NativeSelectionText("North 🇨🇦 South")
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                val selection = NativeTextSelection(RecyclerView(activity))
                val row = TextView(activity).apply { text = prepared.text }
                val arguments = Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 6)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, 8)
                }
                try {
                    selection.updateSource(1, prepared.text)
                    selection.bindRow(row, 0, prepared.text.length)
                    assertFalse(row.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, arguments))
                    val startHere = 0x0102a001
                    val extendHere = 0x0102a002
                    assertFalse(row.performAccessibilityAction(startHere, null))
                    assertFalse(row.performAccessibilityAction(extendHere, null))
                    assertFalse(selection.hasAnchor())
                    val unpreparedNode = row.createAccessibilityNodeInfo()
                    try { assertTrue(unpreparedNode.actionList.none { it.id == startHere || it.id == extendHere }) }
                    finally { unpreparedNode.recycle() }
                    assertFalse(selection.installPreparedText(2, prepared))
                    assertFalse(selection.installPreparedText(1, foreign))
                    assertTrue(selection.installPreparedText(1, prepared))
                    assertSame(prepared, selection.preparedTextFor(1, prepared.text))
                    assertTrue(row.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, arguments))
                    assertTrue(selection.hasSelection())
                    selection.updateSource(2, prepared.text)
                    assertNull(selection.preparedTextFor(2, prepared.text))
                    selection.bindRow(row, 0, prepared.text.length)
                    assertFalse(row.performAccessibilityAction(startHere, null))
                    assertFalse(row.performAccessibilityAction(extendHere, null))
                    assertFalse(selection.hasAnchor())
                    assertFalse(selection.installPreparedText(1, prepared))
                    assertTrue(selection.installPreparedText(2, prepared))
                    assertSame(prepared, selection.preparedTextFor(2, prepared.text))
                } finally { selection.close() }
            }
        }
    }

    @Test fun accessibilityPartialEmojiSelectionCopiesTheWholeCluster() {
        MountedRows().use { h ->
            for ((index, symbol) in listOf("👍🏽", "🇨🇦", "👨‍👩‍👧‍👦", "✈️", "1️⃣", "e\u0301").withIndex()) {
                h.ui { h.replace(100L + index, "North $symbol South", "tail", "\n") }
                h.awaitRows()
                h.ui {
                    val partialEnd = 6 + Character.charCount(symbol.codePointAt(0))
                    for ((first, last) in listOf(6 to partialEnd, partialEnd to 6)) {
                        h.requestFirst(first, last)
                        h.assertRange(6, 6 + symbol.length)
                        h.copyExpected(symbol)
                    }
                    h.requestFirst(7, 7)
                    h.assertRange(6, 6)
                    assertTrue(h.selection.hasAnchor())
                }
            }
        }
    }

    @Test fun handleReleaseSamplesItsFinalPositionAcrossRows() {
        MountedRows().use { h ->
            h.ui {
                h.selectFirst(0, 5)
                val end = h.grab(0, 5, NativeReaderSelectionHandle.End)
                assertTrue(h.move(end, 4))
                h.assertRange(0, 4)
                assertTrue(h.upAt(end, 9))
                h.assertRange(0, 9)
                h.copyExpected("first sec")
            }
        }
    }

    @Test fun gapReleaseAndCancelKeepTheLastAcceptedRange() {
        MountedRows().use { h ->
            h.ui {
                h.selectFirst(0, 5)
                val end = h.grab(0, 5, NativeReaderSelectionHandle.End)
                assertTrue(h.move(end, 9))
                h.assertRange(0, 9)
                assertTrue(h.send(end, MotionEvent.ACTION_UP, PointF(-10000f, -10000f)))
                h.assertRange(0, 9)
                val cancelled = h.grab(0, 9, NativeReaderSelectionHandle.End)
                assertTrue(h.move(cancelled, 8))
                val final = h.target(11)
                assertTrue(h.send(cancelled, MotionEvent.ACTION_CANCEL,
                    PointF(final.x - cancelled.grabX, final.y - cancelled.grabY)))
                h.assertRange(0, 8)
                h.copyExpected("first se")
            }
        }
    }

    @Test fun stationaryHoldReleaseKeepsItsWholeWord() {
        MountedRows().use { h ->
            lateinit var press: Gesture
            h.ui { press = h.ordinaryDown(2) }
            h.awaitLongPressDeadline()
            h.ui {
                h.assertRange(0, 5)
                assertTrue(h.up(press))
                h.assertRange(0, 5)
                h.copyExpected("first")
            }
        }
    }

    @Test fun initialHoldUsesEmojiInteriorButPreservesTheFollowingSpace() {
        // In particular, the emoji's trailing half has nearest caret 10 (the following space).
        for ((first, last, fraction) in listOf(Triple(6, 10, .25f), Triple(6, 10, .75f),
            Triple(10, 11, .25f), Triple(10, 11, .75f))) {
            MountedRows().use { h ->
                h.ui { h.replace(81, "North 👍🏽 South\n", "other") }
                h.awaitRows()
                lateinit var press: Gesture
                h.ui {
                    val point = h.spanPoint(first, last, fraction)
                    if (first == 6 && fraction == .75f) h.assertNearestDisplay(point, 10)
                    press = h.ordinaryDownAt(point)
                }
                h.awaitLongPressDeadline()
                h.ui {
                    h.assertRange(first, last)
                    assertTrue(h.up(press))
                    h.assertRange(first, last)
                }
            }
        }
    }

    @Test fun initialHoldOnTrailingLetterUsesItsWordInBothDirections() {
        for (text in listOf("abc def", "אבג דהו")) {
            MountedRows().use { h ->
                h.ui { h.replace(82, text, "other") }
                h.awaitRows()
                lateinit var press: Gesture
                h.ui {
                    assertEquals(text[0] == 'א', h.row(0).layout.isRtlCharAt(2))
                    val point = h.spanPoint(2, 3, .75f)
                    h.assertNearestDisplay(point, 3)
                    press = h.ordinaryDownAt(point)
                }
                h.awaitLongPressDeadline()
                h.ui { h.assertRange(0, 3); assertTrue(h.up(press)); h.assertRange(0, 3) }
            }
        }
    }

    @Test fun initialEmojiHoldUsesTheTouchedSoftWrappedLine() {
        val prefix = "prefix ".repeat(6)
        MountedRows().use { h ->
            h.ui { h.replace(83, prefix + "👍🏽 rest\n", "other") }
            h.awaitRows()
            h.ui {
                h.row(0).layoutParams = h.row(0).layoutParams.apply {
                    width = h.list.context.readerDp(140)
                    height = h.list.context.readerDp(240)
                }
            }
            h.awaitRows()
            lateinit var press: Gesture
            h.ui {
                assertTrue(h.row(0).layout.getLineForOffset(prefix.length) > 0)
                val point = h.spanPoint(prefix.length, prefix.length + 4, .75f)
                h.assertNearestDisplay(point, prefix.length + 4)
                press = h.ordinaryDownAt(point)
            }
            h.awaitLongPressDeadline()
            h.ui {
                h.assertRange(prefix.length, prefix.length + 4)
                assertTrue(h.up(press))
                h.assertRange(prefix.length, prefix.length + 4)
            }
        }
    }

    @Test fun initialHoldInGeneratedProjectionGapDoesNotCaptureAdjacentGlyph() {
        val projection = MarkdownTextProjection(0, "A B", "A\ufffc B", intArrayOf(0, 1, 1, 2, 3))
        MountedRows().use { h ->
            h.ui { h.replace(84, "A B", "other", projection = projection) }
            h.awaitRows()
            h.ui {
                h.row(0).text = SpannableString(projection.displayText).apply {
                    setSpan(object : ReplacementSpan() {
                        override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int,
                            fm: Paint.FontMetricsInt?): Int = h.list.context.readerDp(80)
                        override fun draw(canvas: Canvas, text: CharSequence, start: Int, end: Int,
                            x: Float, top: Int, y: Int, bottom: Int, paint: Paint) = Unit
                    }, 1, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            h.awaitRows()
            lateinit var press: Gesture
            h.ui { press = h.ordinaryDownAt(h.spanPoint(1, 2, .25f)) }
            h.awaitLongPressDeadline()
            h.ui { h.assertRange(1, 2); assertTrue(h.up(press)); h.assertRange(1, 2) }
        }
    }

    @Test fun heldWordReleaseBeyondSlopSamplesWithoutAnIntermediateMove() {
        MountedRows().use { h ->
            lateinit var press: Gesture
            h.ui { press = h.ordinaryDown(2) }
            h.awaitLongPressDeadline()
            h.ui {
                h.assertRange(0, 5)
                assertTrue(h.upAt(press, 9))
                h.assertRange(0, 9)
                h.copyExpected("first sec")
            }
        }
    }

    @Test fun stationaryHoldKeepsTheWholeWordUntilThePointerDrags() {
        MountedRows().use { h ->
            lateinit var press: Gesture
            h.ui { press = h.ordinaryDown(2) }
            h.awaitLongPressDeadline()
            h.ui {
                h.assertRange(0, 5)
                assertTrue(h.send(press, MotionEvent.ACTION_MOVE))
                h.assertRange(0, 5)
                assertTrue(h.move(press, 9))
                h.assertRange(0, 9)
                assertTrue(h.upAt(press, 11))
                h.assertRange(0, 11)
            }
        }
    }

    @Test fun recycledRowsReleaseSelectionAndDoNotAccumulateBindings() {
        val prepared = NativeSelectionText("alpha beta")
        launchReaderTestActivity().use { scenario ->
            lateinit var selection: NativeTextSelection
            lateinit var row: TextView
            scenario.onActivity { activity ->
                val host = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                val list = RecyclerView(activity)
                row = TextView(activity).apply { text = "alpha" }
                host.addView(list)
                host.addView(row)
                activity.setContentView(host)
                selection = NativeTextSelection(list)
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity { activity ->
                try {
                    selection.updateSource(1, "alpha beta")
                    assertTrue(selection.installPreparedText(1, prepared))
                    selection.bindRow(row, 0, 5)
                    val arguments = Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, 5)
                    }
                    assertTrue(row.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, arguments))
                    assertTrue(selection.hasSelection())
                    fun selected() = (row.text as Spanned).getSpans(0, row.text.length, BackgroundColorSpan::class.java).isNotEmpty()
                    assertTrue(selected())
                    selection.unbindRow(row)
                    assertFalse("Unbinding removes a retired row's selection paint", selected())
                    assertTrue(row.createAccessibilityNodeInfo().actionList.none { it.label == "Start selection here" })
                    assertTrue("Evicting a row must retain canonical selection", selection.hasSelection())
                    selection.bindRow(row, 0, 5)
                    assertTrue("Reattaching the source row restores its selection", selected())
                    selection.unbindRow(row)
                    row.text = " beta"
                    selection.bindRow(row, 5, 5)
                    assertFalse("A recycled row must not inherit unrelated source selection", selected())
                    selection.unbindRow(row)

                    val rows = NativeTextSelection::class.java.getDeclaredField("rows").apply { isAccessible = true }
                        .get(selection) as Map<*, *>
                    repeat(4096) {
                        val recycled = TextView(activity).apply { text = "alpha" }
                        selection.bindRow(recycled, 0, 5)
                        assertEquals(1, rows.size)
                        selection.unbindRow(recycled)
                    }
                    assertTrue("Retired rows must not remain registered", rows.isEmpty())
                    selection.bindRow(row, 5, 5)
                    selection.updateSource(2, "replacement")
                    assertTrue(rows.isEmpty())
                    assertFalse(selection.hasSelection())
                    assertTrue(row.createAccessibilityNodeInfo().actionList.none { it.label == "Start selection here" })
                } finally { selection.close() }
            }
        }

        MountedRows().use { h ->
            h.ui {
                h.selectAll()
                assertEquals(listOf(true to 1L), h.interactions.map { it.second to it.third })
                val drag = h.grab(0, 12, NativeReaderSelectionHandle.End)
                val retired = h.row(0)
                h.selection.unbindRow(retired)
                retired.text = "retired"
                assertTrue(h.move(drag, 9))
                assertTrue(h.up(drag))
                assertTrue("Recycling another row must not cancel the canonical drag", h.selection.hasSelection())
                assertEquals("UP retains the held range's font-layout owner",
                    listOf(true to 1L), h.interactions.map { it.second to it.third })
                assertTrue(h.paint(retired).isEmpty())
                assertEquals(listOf(0 to 3), h.paint(h.row(1)))
                h.bind(0)
                h.assertRange(0, 9)
            }
            h.awaitRows()
            h.ui {
                h.selectAll()
                val drag = h.grab(0, 12, NativeReaderSelectionHandle.End)
                val retainedStart = h.action(h.row(0), "Start selection here")
                val beforeInactivity = h.interactions.toList()
                h.selection.setActive(false)
                assertEquals("Hiding a retained range is not its release", beforeInactivity, h.interactions)
                assertFalse(h.row(0).performAccessibilityAction(retainedStart, null))
                assertFalse(h.move(drag, 3))
                h.selection.setActive(true)
                h.selectAll()
                assertFalse(h.move(drag, 1))
                assertFalse(h.up(drag))
                h.assertRange(0, 12)
            }
            lateinit var retiredDocumentDrag: Gesture
            h.ui {
                retiredDocumentDrag = h.grab(0, 12, NativeReaderSelectionHandle.End)
                val beforeReplacement = h.interactions.size
                h.replace(2L, "newer ", "page")
                assertFalse(h.selection.hasSelection())
                assertEquals(beforeReplacement + 1, h.interactions.size)
                assertEquals(false to 1L, h.interactions.last().let { it.second to it.third })
            }
            h.awaitRows()
            h.ui {
                h.selectAll()
                val renewed = h.interactions.toList()
                assertEquals(true to 2L, renewed.last().let { it.second to it.third })
                assertFalse(h.move(retiredDocumentDrag, 1))
                assertFalse(h.up(retiredDocumentDrag))
                h.assertRange(0, 10)
                assertEquals("An old document's gesture tail cannot release its replacement", renewed, h.interactions)
                h.copyExpected("newer page")
                h.selectAll()
                val closedDrag = h.grab(0, 10, NativeReaderSelectionHandle.End)
                val beforeClose = h.interactions.size
                h.selection.close()
                assertEquals(beforeClose + 1, h.interactions.size)
                assertEquals(false to 2L, h.interactions.last().let { it.second to it.third })
                val closedEvents = h.interactions.toList()
                assertFalse(h.move(closedDrag, 3))
                assertFalse(h.up(closedDrag))
                assertFalse(h.selection.hasSelection())
                h.selection.close()
                assertEquals("Closed/retired callbacks must not emit another release", closedEvents, h.interactions)
                val owner = h.interactions.first().first
                h.interactions.forEach { assertSame("The producer retains one opaque owner", owner, it.first) }
                h.list.adapter = null
            }
        }
    }

    @Test fun accessibilitySelectionSpansRowsAndClearsOnDocumentReplacement() {
        launchReaderTestActivity().use { scenario ->
            lateinit var selection: NativeTextSelection
            lateinit var first: TextView
            lateinit var second: TextView
            scenario.onActivity { activity ->
                val host = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                val list = RecyclerView(activity)
                first = TextView(activity).apply { text = "first " }
                second = TextView(activity).apply { text = "second" }
                host.addView(list)
                host.addView(first)
                host.addView(second)
                activity.setContentView(host)
                selection = NativeTextSelection(list)
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity {
                try {
                    selection.updateSource(1, "first second")
                    selection.bindRow(first, 0, 6)
                    selection.bindRow(second, 6, 6)
                    val start = first.createAccessibilityNodeInfo().actionList.first { it.label == "Start selection here" }.id
                    selection.setActive(false)
                    assertFalse("A retained action must not act while the reader is inactive",
                        first.performAccessibilityAction(start, null))
                    assertTrue(first.createAccessibilityNodeInfo().actionList.none { it.label == "Start selection here" })
                    selection.setActive(true)
                    assertTrue(first.performAccessibilityAction(start, null))
                    val extend = second.createAccessibilityNodeInfo().actionList.first { it.label == "Extend selection to end of this text" }.id
                    assertTrue(second.performAccessibilityAction(extend, null))
                    assertTrue(selection.hasSelection())
                    fun selected(view: TextView): Boolean = (view.text as Spanned)
                        .getSpans(0, view.text.length, BackgroundColorSpan::class.java).isNotEmpty()
                    assertTrue(selected(first))
                    assertTrue(selected(second))
                    selection.updateSource(2, "replacement")
                    assertFalse(selection.hasSelection())
                } finally { selection.close() }
            }
        }

        MountedRows().use { h ->
            lateinit var currentAfterPending: Gesture
            h.ui {
                // Arm the real detector, then claim a handle before Main can run its old timer.
                h.ordinaryDown(2)
                assertEquals("The recognised controller owns its pending long press before a range exists",
                    listOf(true to 1L), h.interactions.map { it.second to it.third })
                h.selectAll()
                currentAfterPending = h.grab(0, 12, NativeReaderSelectionHandle.End)
                assertTrue(h.move(currentAfterPending, 9))
                h.assertRange(0, 9)
            }
            h.awaitLongPressDeadline()
            h.ui {
                h.assertRange(0, 9)
                assertTrue(h.move(currentAfterPending, 11))
                assertTrue(h.up(currentAfterPending))
                h.assertRange(0, 11)
                assertEquals("Pending-to-handle replacement, its stale timer and UP must not pulse release",
                    listOf(true to 1L), h.interactions.map { it.second to it.third })
                h.copyExpected("first secon")
            }

            var normalHeight = 0
            h.ui {
                h.selectAll()
                normalHeight = h.clipAtVisibleEnd(12)
            }
            h.awaitRows()
            h.ui {
                h.assertEndAtBottom(12)
                val clipped = h.grab(0, 12, NativeReaderSelectionHandle.End)
                assertTrue(h.move(clipped, 9)); assertTrue(h.up(clipped))
                h.assertRange(0, 9)
                h.copyExpected("first sec")
                h.list.layoutParams = h.list.layoutParams.apply { height = normalHeight }
            }
            h.awaitRows()
            h.ui {
                h.selectAll()
                val end = h.grab(0, 12, NativeReaderSelectionHandle.End)
                assertTrue(h.move(end, 9)); h.assertRange(0, 9)
                assertTrue(h.move(end, 12)); h.assertRange(0, 12)
                assertTrue(h.move(end, 9)); assertTrue(h.up(end))
                h.assertRange(0, 9)
                val start = h.grab(0, 9, NativeReaderSelectionHandle.Start)
                assertTrue(h.move(start, 2)); h.assertRange(2, 9)
                assertTrue(h.move(start, 0)); h.assertRange(0, 9)
                assertTrue(h.move(start, 11)); h.assertRange(9, 11)
                assertTrue(h.up(start)); h.assertRange(9, 11)
                h.copyExpected("on")
                h.selectAll()
                h.outsideTap()
                h.assertClear()
                h.replace(3L, "first\nline ", "second")
            }
            h.awaitRows()
            h.ui {
                h.selectFirst(0, 5)
                val end = h.grab(0, 5, NativeReaderSelectionHandle.End)
                assertTrue(h.send(end, MotionEvent.ACTION_MOVE))
                h.assertRange(0, 5)
                assertTrue(h.send(end, MotionEvent.ACTION_MOVE, PointF(end.point.x + .2f, end.point.y + .2f)))
                h.assertRange(0, 5)
                assertTrue(h.up(end)); h.assertRange(0, 5)
                h.copyExpected("first")

                h.selectAll()
                val multi = h.grab(0, 17, NativeReaderSelectionHandle.End)
                h.send(multi, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    ids = intArrayOf(0, 1))
                h.assertClear()
                h.send(multi, MotionEvent.ACTION_POINTER_UP, ids = intArrayOf(0, 1))
                h.assertClear()
                h.selectAll()
                h.send(multi, MotionEvent.ACTION_MOVE, h.target(1), intArrayOf(1))
                h.send(multi, MotionEvent.ACTION_UP, ids = intArrayOf(1))
                h.assertRange(0, 17)

                val old = h.grab(0, 17, NativeReaderSelectionHandle.End)
                assertTrue(h.move(old, 14)); h.assertRange(0, 14)
                // A new DOWN replaces a stream whose terminal event never arrived.
                val current = h.grab(0, 14, NativeReaderSelectionHandle.Start)
                assertTrue(h.move(current, 2)); h.assertRange(2, 14)
                h.move(old, 1); h.up(old)
                h.assertRange(2, 14)
                assertTrue(h.move(current, 4)); assertTrue(h.up(current))
                h.assertRange(4, 14)
                h.copyExpected("t\nline sec")

                val projection = MarkdownTextProjection(0, "A B", "A\u2069\n\u2068 B",
                    intArrayOf(0, 1, 1, 1, 1, 2, 3))
                h.replace(4L, "A B", "second", "\n", projection)
            }
            h.awaitRows()
            h.ui {
                h.selectAll()
                val start = h.grab(0, 10, NativeReaderSelectionHandle.Start)
                assertTrue(h.move(start, 2)); assertTrue(h.up(start))
                h.assertRange(2, 10)
                h.copyExpected("B\nsecond")
            }
        }
    }

    private data class Gesture(val downTime: Long, val grabX: Float, val grabY: Float, var point: PointF)
    private data class RowSpec(val start: Int, val text: String, val projection: MarkdownTextProjection? = null) {
        val display get() = projection?.displayText ?: text
    }

    /** Mounted rows exercise the real controller; this is not framework-managed handle UI. */
    private class MountedRows : AutoCloseable {
        private val scenario = launchReaderTestActivity()
        lateinit var list: RecyclerView
        lateinit var selection: NativeTextSelection
        val interactions = mutableListOf<Triple<Any, Boolean, Long>>()
        private lateinit var clipboard: ClipboardManager
        private var originalClip: ClipData? = null
        private var copied = false
        private var closed = false
        private var source = "first second"
        private var sourceKey = 1L
        private var specs = listOf(RowSpec(0, "first "), RowSpec(6, "second"))
        private var lastDown = 0L
        private class Holder(val text: TextView) : RecyclerView.ViewHolder(text)
        private val adapter = object : RecyclerView.Adapter<Holder>() {
            override fun getItemCount() = specs.size
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder = Holder(
                ReaderSelectionText(parent.context, nativeSystemControlPalette(parent.context), NativeTextStyle(16f, 24f)).apply {
                    includeFontPadding = false
                    setPadding(context.readerDp(16), context.readerDp(16), context.readerDp(16), context.readerDp(16))
                    layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.readerDp(96))
                })
            override fun onBindViewHolder(holder: Holder, position: Int) = bindView(holder.text, position)
            override fun onViewRecycled(holder: Holder) { selection.unbindRow(holder.text) }
            override fun onViewDetachedFromWindow(holder: Holder) { selection.unbindRow(holder.text) }
            override fun onViewAttachedToWindow(holder: Holder) {
                val position = holder.bindingAdapterPosition
                if (position in specs.indices) bindView(holder.text, position)
            }
        }
        init {
            try {
                ui { activity ->
                    val configured = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply { fontScale = 1f })
                    val context = object : ContextWrapper(activity) {
                        override fun getResources() = configured.resources
                    }
                    list = RecyclerView(context).apply {
                        layoutDirection = View.LAYOUT_DIRECTION_LTR
                        layoutManager = LinearLayoutManager(context)
                        setPadding(0, context.readerDp(12), 0, context.readerDp(24))
                        clipToPadding = false
                        itemAnimator = null
                    }
                    selection = NativeTextSelection(list) { owner, active, identity ->
                        interactions += Triple(owner, active, identity)
                    }
                    selection.updateSource(1L, source)
                    list.adapter = adapter
                    activity.setContentView(FrameLayout(activity).apply {
                        addView(list, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                    })
                    clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    originalClip = clipboard.primaryClip
                }
                awaitRows()
            } catch (failure: Throwable) {
                try { close() } catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
                throw failure
            }
        }
        fun ui(action: (ReaderTestActivity) -> Unit) = scenario.onActivity {
            it.verifyTestDisplay()
            action(it)
        }
        fun row(index: Int) = (requireNotNull(list.findViewHolderForAdapterPosition(index)) as Holder).text
        private fun bindView(view: TextView, index: Int) {
            selection.unbindRow(view)
            val spec = specs[index]
            view.text = spec.display
            selection.bindRow(view, spec.start, spec.text.length, spec.projection)
        }
        fun bind(index: Int) = bindView(row(index), index)
        fun replace(key: Long, first: String, second: String, separator: String = "", projection: MarkdownTextProjection? = null) {
            source = first + separator + second
            sourceKey = key
            specs = listOf(RowSpec(0, first, projection), RowSpec(first.length + separator.length, second))
            selection.updateSource(key, source)
            adapter.notifyDataSetChanged()
        }
        fun replaceSourceRows(key: Long, canonical: String, rows: List<RowSpec>) {
            require(rows.isNotEmpty() && rows.size <= 2)
            require(rows.all { it.start >= 0 && it.start + it.text.length <= canonical.length &&
                canonical.regionMatches(it.start, it.text, 0, it.text.length) })
            source = canonical
            sourceKey = key
            specs = rows
            selection.updateSource(key, canonical)
            adapter.notifyDataSetChanged()
        }
        fun awaitRows() {
            // This helper runs on the instrumentation thread, outside scenario.onActivity.
            val prepared = NativeSelectionText(source)
            ui { assertTrue(selection.installPreparedText(sourceKey, prepared)) }
            val deadline = SystemClock.uptimeMillis() + 20_000
            while (true) {
                var ready = false
                ui { ready = list.hasWindowFocus() && !list.isLayoutRequested && !list.hasPendingAdapterUpdates() &&
                    specs.indices.all { index -> (list.findViewHolderForAdapterPosition(index) as? Holder)?.text?.let {
                        it.isShown && it.layout != null && !it.isLayoutRequested && it.text.toString() == specs[index].display
                    } == true } }
                if (ready) return
                check(SystemClock.uptimeMillis() < deadline) { "Mounted selection rows did not settle" }
                SystemClock.sleep(16)
            }
        }
        fun action(row: TextView, label: String): Int {
            val node = row.createAccessibilityNodeInfo()
            return try { node.actionList.single { it.label?.toString() == label }.id } finally { node.recycle() }
        }
        fun selectAll() {
            assertTrue(row(0).performAccessibilityAction(action(row(0), "Start selection here"), null))
            assertTrue(row(1).performAccessibilityAction(action(row(1), "Extend selection to end of this text"), null))
            assertRange(0, source.length)
        }
        fun selectFirst(start: Int, end: Int) {
            requestFirst(start, end)
            assertRange(start, end)
        }
        fun requestFirst(start: Int, end: Int) {
            val arguments = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end)
            }
            assertTrue(row(0).performAccessibilityAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, arguments))
        }
        fun paint(view: TextView): List<Pair<Int, Int>> = (view.text as? Spanned)?.let { text ->
            text.getSpans(0, text.length, BackgroundColorSpan::class.java).map { text.getSpanStart(it) to text.getSpanEnd(it) }
        }.orEmpty()
        fun assertRange(start: Int, end: Int) {
            assertEquals(start != end, selection.hasSelection())
            for ((index, spec) in specs.withIndex()) {
                val first = (start - spec.start).coerceIn(0, spec.text.length)
                val last = (end - spec.start).coerceIn(0, spec.text.length)
                val expected = if (first < last) {
                    val display = spec.projection?.displayRange(first, last) ?: (first until last)
                    listOf(display.first to display.last + 1)
                } else emptyList()
                assertEquals("Canonical range $start..$end in row $index", expected, paint(row(index)))
            }
        }
        fun assertClear() { assertFalse(selection.hasSelection()); specs.indices.forEach { assertTrue(paint(row(it)).isEmpty()) } }
        private fun location(index: Int, offset: Int, start: Boolean, baseline: Boolean): PointF {
            val spec = specs[index]
            val view = row(index)
            val local = offset - spec.start
            val display = if (start && local < spec.text.length) spec.projection?.displayGlyph(local) ?: local
                else spec.projection?.displayRange(0, local)?.let { it.last + 1 } ?: local
            val layout = requireNotNull(view.layout)
            val line = layout.getLineForOffset(display)
            val rowPosition = IntArray(2).also(view::getLocationOnScreen)
            val listPosition = IntArray(2).also(list::getLocationOnScreen)
            return PointF(rowPosition[0] - listPosition[0] + view.totalPaddingLeft - view.scrollX + layout.getPrimaryHorizontal(display),
                (rowPosition[1] - listPosition[1] + view.totalPaddingTop - view.scrollY +
                    if (baseline) layout.getLineBaseline(line) else layout.getLineBottom(line)).toFloat())
        }
        private fun endpoint(offset: Int, start: Boolean, baseline: Boolean = false): PointF {
            val index = specs.indexOfFirst { spec ->
                val local = offset - spec.start
                if (start) local in 0 until spec.text.length else local in 1..spec.text.length
            }
            check(index >= 0)
            return location(index, offset, start, baseline)
        }
        fun target(offset: Int): PointF {
            val index = specs.indexOfFirst { offset in it.start..it.start + it.text.length }
            check(index >= 0)
            return location(index, offset, true, true)
        }
        fun clipAtVisibleEnd(offset: Int): Int {
            val previous = list.layoutParams.height
            val bottom = kotlin.math.ceil(endpoint(offset, false).y.toDouble()).toInt()
            list.layoutParams = list.layoutParams.apply { height = bottom }
            return previous
        }
        fun assertEndAtBottom(offset: Int) = assertEquals(list.height.toFloat(), endpoint(offset, false).y, 1f)
        private fun nextDown(): Long = maxOf(SystemClock.uptimeMillis(), lastDown + 1).also { lastDown = it }
        fun ordinaryDown(offset: Int): Gesture {
            return ordinaryDownAt(target(offset))
        }
        fun ordinaryDownAt(point: PointF): Gesture {
            assertFalse(selection.hasSelection())
            val pending = Gesture(nextDown(), 0f, 0f, point)
            assertFalse(send(pending, MotionEvent.ACTION_DOWN))
            return pending
        }
        /** Sample inside a displayed advance, not at the character's insertion caret. */
        fun spanPoint(first: Int, last: Int, fraction: Float): PointF {
            val view = row(0)
            val layout = requireNotNull(view.layout)
            val line = layout.getLineForOffset(first)
            assertEquals(line, layout.getLineForOffset(last - 1))
            val startX = layout.getPrimaryHorizontal(first)
            val endX = if (layout.getLineForOffset(last) == line) layout.getPrimaryHorizontal(last)
                else if (layout.getParagraphDirection(line) < 0) layout.getLineLeft(line) else layout.getLineRight(line)
            assertTrue(kotlin.math.abs(endX - startX) > 2f)
            val rowPosition = IntArray(2).also(view::getLocationOnScreen)
            val listPosition = IntArray(2).also(list::getLocationOnScreen)
            return PointF(rowPosition[0] - listPosition[0] + view.totalPaddingLeft - view.scrollX +
                startX + (endX - startX) * fraction,
                (rowPosition[1] - listPosition[1] + view.totalPaddingTop - view.scrollY +
                    layout.getLineBaseline(line)).toFloat())
        }
        fun assertNearestDisplay(point: PointF, expected: Int) {
            val view = row(0)
            val rowPosition = IntArray(2).also(view::getLocationOnScreen)
            val listPosition = IntArray(2).also(list::getLocationOnScreen)
            val x = point.x + listPosition[0] - rowPosition[0] - view.totalPaddingLeft + view.scrollX
            val y = point.y + listPosition[1] - rowPosition[1] - view.totalPaddingTop + view.scrollY
            val layout = requireNotNull(view.layout)
            assertEquals(expected, layout.getOffsetForHorizontal(layout.getLineForVertical(y.toInt()), x))
        }
        fun awaitLongPressDeadline() {
            val barrier = java.util.concurrent.CountDownLatch(1)
            val callback = Runnable { barrier.countDown() }
            val delay = android.view.ViewConfiguration.getTapTimeout().toLong() +
                android.view.ViewConfiguration.getLongPressTimeout() + 1L
            var failure: Throwable? = null
            try {
                ui { assertTrue(list.postDelayed(callback, delay)) }
                barrier.await()
            } catch (caught: Throwable) {
                failure = caught
                throw caught
            } finally {
                try { ui { list.removeCallbacks(callback) } } catch (cleanup: Throwable) {
                    val original = failure
                    if (original == null) throw cleanup
                    if (original !== cleanup) original.addSuppressed(cleanup)
                }
            }
        }
        fun grab(start: Int, end: Int, wanted: NativeReaderSelectionHandle): Gesture {
            val first = endpoint(start, true)
            val last = endpoint(end, false)
            val clip = Rect().also { assertTrue(list.getLocalVisibleRect(it)) }
            val probe = ReaderSelectionGrips(list.context)
            probe.setViewport(RectF(clip))
            probe.place(NativeReaderSelectionHandle.Start, first.x, first.y, rtl = false, visible = true)
            probe.place(NativeReaderSelectionHandle.End, last.x, last.y, rtl = false, visible = true)
            val glyph = RectF().also { assertTrue(probe.copyPaintedBounds(wanted, it)) }
            val attr = if (wanted == NativeReaderSelectionHandle.Start) android.R.attr.textSelectHandleLeft
                else android.R.attr.textSelectHandleRight
            val style = list.context.obtainStyledAttributes(null, intArrayOf(attr), android.R.attr.textViewStyle, 0)
            try {
                val icon = requireNotNull(style.getDrawable(0))
                assertEquals("The fitted handle retains its full intrinsic width", icon.intrinsicWidth.toFloat(), glyph.width(), .001f)
                assertEquals("The fitted handle retains its full intrinsic height", icon.intrinsicHeight.toFloat(), glyph.height(), .001f)
            } finally { style.recycle() }
            val bounds = RectF().also { assertTrue(probe.copyTouchBounds(wanted, it)) }
            val visual = if (wanted == NativeReaderSelectionHandle.Start) first else last
            val points = listOf(PointF(bounds.centerX(), bounds.centerY()), PointF(visual.x, visual.y + 1f),
                PointF(bounds.left + 1f, bounds.top + 1f), PointF(bounds.right - 1f, bounds.bottom - 1f))
            val point = requireNotNull(points.firstOrNull { bounds.contains(it.x, it.y) && probe.pick(it.x, it.y) == wanted })
            probe.clear()
            val hit = endpoint(if (wanted == NativeReaderSelectionHandle.Start) start else end,
                wanted == NativeReaderSelectionHandle.Start, true)
            val gesture = Gesture(nextDown(), hit.x - point.x, hit.y - point.y, point)
            assertTrue("The real controller must claim the themed endpoint hit", send(gesture, MotionEvent.ACTION_DOWN))
            return gesture
        }
        fun move(gesture: Gesture, offset: Int): Boolean {
            val target = target(offset)
            return send(gesture, MotionEvent.ACTION_MOVE, PointF(target.x - gesture.grabX, target.y - gesture.grabY))
        }
        fun up(gesture: Gesture) = send(gesture, MotionEvent.ACTION_UP)
        fun upAt(gesture: Gesture, offset: Int): Boolean {
            val target = target(offset)
            return send(gesture, MotionEvent.ACTION_UP, PointF(target.x - gesture.grabX, target.y - gesture.grabY))
        }
        fun send(gesture: Gesture, action: Int, point: PointF = gesture.point, ids: IntArray = intArrayOf(0)): Boolean {
            gesture.point = point
            val properties = Array(ids.size) { index -> MotionEvent.PointerProperties().apply {
                id = ids[index]; toolType = MotionEvent.TOOL_TYPE_FINGER
            } }
            val coordinates = Array(ids.size) { index -> MotionEvent.PointerCoords().apply {
                x = point.x + index * 10f; y = point.y + index * 10f; pressure = 1f; size = 1f
            } }
            val event = MotionEvent.obtain(gesture.downTime, maxOf(SystemClock.uptimeMillis(), gesture.downTime + 1),
                action, ids.size, properties, coordinates, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            return try { selection.onTouchEvent(event) } finally { event.recycle() }
        }
        fun outsideTap() {
            val outside = Gesture(nextDown(), 0f, 0f, PointF(list.width - 1f, list.height - 1f))
            send(outside, MotionEvent.ACTION_DOWN); send(outside, MotionEvent.ACTION_UP)
        }
        fun copyExpected(expected: String, target: View = row(0)) {
            check(originalClip?.let { clip -> (0 until clip.itemCount).all {
                clip.getItemAt(it).uri == null && clip.getItemAt(it).intent == null && clip.getItemAt(it).text != null
            } } != false) { "A restorable plain-text clipboard is required" }
            copied = true
            assertTrue(target.performAccessibilityAction(AccessibilityNodeInfo.ACTION_COPY, null))
            assertEquals(expected, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        }
        override fun close() {
            if (closed) return
            closed = true
            var failure: Throwable? = null
            fun cleanup(action: () -> Unit) {
                try { action() } catch (caught: Throwable) {
                    val first = failure
                    if (first == null) failure = caught else if (first !== caught) first.addSuppressed(caught)
                }
            }
            cleanup { ui {
                cleanup { if (::selection.isInitialized) selection.close() }
                cleanup { if (::list.isInitialized) list.adapter = null }
                cleanup { if (copied) originalClip?.let(clipboard::setPrimaryClip) ?: clipboard.clearPrimaryClip() }
            } }
            cleanup { scenario.close() }
            failure?.let { throw it }
        }
    }
}
