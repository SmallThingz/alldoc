package app.smallthingz.alldoc.ui

import android.graphics.Color
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.PointF
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.os.Bundle
import android.os.SystemClock
import android.util.TypedValue
import android.text.Spanned
import android.text.style.ReplacementSpan
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.TextView
import androidx.annotation.RequiresApi
import androidx.core.graphics.ColorUtils
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.engine.DiagramGraphic
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.TextBox
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.TextPosition
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.PaperTexture
import app.smallthingz.alldoc.theme.ThemeSettings
import app.smallthingz.alldoc.theme.ReadingMode
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.controls.textSurfaceRange
import smallthingz.ui.scroll.NativeScrollIndicatorHorizontalScrollView
import smallthingz.ui.scroll.horizontalContentGutterPx
import smallthingz.ui.reverb.ReverbDesign
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import smallthingz.ui.graphics.NoiseDrawable
import smallthingz.ui.graphics.NoiseTexture
import smallthingz.ui.components.NativeText

class NativeReaderTextViewTest {
    @get:org.junit.Rule val caseDeadline = ReaderNativePortDeadline()

    @Test fun horizontalChromeUsesAppPaletteAboveDocumentPaperWithoutMovingSource() {
        val flow = MarkdownDocument.parse("```text\nHorizontalWitness " + "gy_descenders_".repeat(80) + "\n```")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        lateinit var view: NativeReaderTextView
        lateinit var root: FrameLayout
        lateinit var readerState: NativeReaderTextState
        fun scroll(): NativeScrollIndicatorHorizontalScrollView = requireNotNull(
            horizontalParent(requireNotNull(textRow(view, "HorizontalWitness"))) as? NativeScrollIndicatorHorizontalScrollView)
        fun assertThumbColor(expected: Int) {
            val host = scroll()
            val hostAt = IntArray(2).also(host::getLocationOnScreen)
            val rootAt = IntArray(2).also(root::getLocationOnScreen)
            val bitmap = Bitmap.createBitmap(host.width, host.height, Bitmap.Config.ARGB_8888)
            try {
                // Draw through the actual parent: a direct scrolled-child draw misses View's -scroll transform.
                val canvas = Canvas(bitmap)
                canvas.translate((rootAt[0] - hostAt[0]).toFloat(), (rootAt[1] - hostAt[1]).toFloat())
                root.draw(canvas)
                var matching = 0
                val gutter = ReverbDesign.appearance.scrollIndicator.horizontalContentGutterPx(host.resources.displayMetrics.density)
                for (y in (host.height - gutter).coerceAtLeast(0) until host.height) for (x in 0 until host.width) {
                    val pixel = bitmap.getPixel(x, y)
                    if (expected == Color.BLUE && Color.blue(pixel) > Color.red(pixel) + 40 && Color.blue(pixel) > Color.green(pixel) + 40 ||
                        expected == Color.CYAN && Color.green(pixel) > Color.red(pixel) + 40 && Color.blue(pixel) > Color.red(pixel) + 40)
                        matching++
                }
                assertTrue("The real gutter must contain app-bound contrasting thumb pixels", matching > 0)
            } finally { bitmap.recycle() }
        }
        launchReaderTestActivity().use { scenario ->
            try {
                scenario.onActivity { activity ->
                    view = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks({ _, _ -> }, {}, { _, _ -> }, { _, _, _ -> }))
                    root = FrameLayout(activity)
                    root.addView(view, FrameLayout.LayoutParams(activity.readerDp(280), activity.readerDp(200)))
                    activity.setContentView(root)
                    // App DARK + document LIGHT; a deliberate opaque ink witnesses palette forwarding.
                    view.applyAppPalette(NativeReaderTheme.palette(activity, AppTheme.DARK).copy(muted = Color.BLUE))
                    readerState = NativeReaderTextState(801, flow.plainText, flow, false, TextPosition(),
                        Color.BLACK, Color.WHITE, "", true, ThemeSettings(ReadingMode.ORIGINAL))
                    view.bind(readerState)
                }
                await(scenario, "overflowing source and real bottom gutter") {
                    textRow(view, "HorizontalWitness")?.let { text ->
                        horizontalParent(text)?.let { it.canScrollHorizontally(1) && !it.isLayoutRequested && !text.isLayoutRequested } == true
                    } == true
                }
                scenario.onActivity {
                    val host = scroll()
                    val text = host.getChildAt(0) as TextView
                    assertFalse("Only platform artwork is replaced", host.isHorizontalScrollBarEnabled)
                    assertTrue(host.clipIndicatorContentToBottomPadding)
                    assertTrue("Complete descenders end above the gutter", text.bottom <= host.height - host.paddingBottom)
                    val canonical = text.text.toString()
                    host.scrollTo(view.context.readerDp(40), 0)
                    val offset = host.scrollX
                    assertTrue(offset > 0)
                    assertThumbColor(Color.BLUE)
                    view.applyAppPalette(NativeReaderTheme.palette(view.context, AppTheme.LIGHT).copy(muted = Color.BLUE))
                    assertEquals("Palette changes must not pan source/table groups", offset, host.scrollX)
                    assertEquals(canonical, text.text.toString())
                    assertThumbColor(Color.BLUE)
                    // Opposite pairing; document appearance changes do not supply the thumb's app preset.
                    view.applyAppPalette(NativeReaderTheme.palette(view.context, AppTheme.LIGHT).copy(muted = Color.CYAN))
                    readerState = readerState.copy(foreground = Color.WHITE, background = Color.BLACK,
                        settings = ThemeSettings(ReadingMode.ADAPTIVE, paper = true, paperRoughness = 100))
                    view.bind(readerState)
                }
                await(scenario, "dark document rebound") { textRow(view, "HorizontalWitness")?.isLayoutRequested == false && !view.isLayoutRequested }
                scenario.onActivity {
                    assertThumbColor(Color.CYAN)
                    val adapter = requireNotNull(view.adapter)
                    view.adapter = null // Retires actual holders through RecyclerView's normal recycle path.
                    view.adapter = adapter
                }
                await(scenario, "new holders after retirement") { textRow(view, "HorizontalWitness")?.let {
                    !it.isLayoutRequested && horizontalParent(it)?.canScrollHorizontally(1) == true
                } == true }
                scenario.onActivity { assertThumbColor(Color.CYAN) }
            } finally {
                scenario.onActivity { view.dispose() }
                scope.cancel()
            }
        }
    }

    @Test(timeout = 45_000)
    @RequiresApi(29)
    @SdkSuppress(minSdkVersion = 29)
    fun horizontalGutterRetainsForegroundGrainAcrossDocumentPaperInWindow() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val nonce = args.getString("alldocEvidenceNonce")
        assumeTrue("Supply a fresh reader gutter evidence nonce", nonce != null)
        require(requireNotNull(nonce).matches(Regex("[a-f0-9]{32}")))
        require(listOf("listener", "alldocDisplayId", "alldocHeadless").none(args::containsKey))
        checkOwnedPdfWindowFixtureAdmission()

        val directory = File(instrumentation.targetContext.cacheDir, "reader-gutter-$nonce")
        check(directory.mkdir()) { "Evidence nonce was already used" }
        val markdown = "```text\nGutterWitness " + "gy_descenders_".repeat(16) + "\n```"
        val flow = MarkdownDocument.parse(markdown)
        val appearance = AppAppearance(AppTheme.LIGHT, paper = false, tint = false)
        val off = ThemeSettings(ReadingMode.ADAPTIVE_LIGHT, paper = false, tint = false, paperRoughness = 100)
        // Opaque contrasting ink lets the sampled thumb interior isolate app grain from the page beneath it.
        val ink = Color.rgb(32, 32, 32)
        val phases = JSONArray()
        val report = JSONObject().put("schema", 1).put("nonce", nonce).put("status", "failed").put("phases", phases)
        var failure: Throwable? = null
        try {
            report.put("appTheme", appearance.theme.name).put("appPaper", appearance.paper).put("appTint", appearance.tint)
                .put("documentMode", off.mode.name).put("documentTint", off.tint).put("roughness", off.paperRoughness)
                .put("thumbInk", ink).put("sourceSha256", gutterSha256(markdown.byteInputStream()))
                .put("targetApkSha256", gutterSha256(File(instrumentation.targetContext.applicationInfo.sourceDir).inputStream()))
                .put("testApkSha256", gutterSha256(File(instrumentation.context.applicationInfo.sourceDir).inputStream()))
            NoiseTexture.prepare()
            val noiseDeadline = caseDeadline.conditionDeadline(5_000)
            while (NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND) == null) {
                caseDeadline.check(noiseDeadline)
                SystemClock.sleep(16)
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            try {
                launchReaderTestActivity().use { scenario ->
                    var mounted: NativeReaderTextView? = null
                    lateinit var view: NativeReaderTextView
                    lateinit var owner: ReaderTestActivity
                    var settings = off
                    var expectedOffset = 0
                    var expectedWidth = 0
                    fun bind(next: ThemeSettings) {
                        settings = next
                        val colors = DocumentColors.palette(next)
                        view.bind(NativeReaderTextState(802, flow.plainText, flow, false, TextPosition(),
                            colors.foreground, colors.background, "", true, next))
                    }
                    fun frame(activity: ReaderTestActivity): GutterWindow? {
                        if (activity !== owner || activity.window.decorView.display?.displayId != Display.DEFAULT_DISPLAY ||
                            !view.hasWindowFocus() || !view.isHardwareAccelerated || view.rootView !== activity.window.decorView ||
                            !view.isShown || view.isLayoutRequested || view.hasPendingAdapterUpdates()) return null
                        val text = textRow(view, "GutterWitness") ?: return null
                        val host = horizontalParent(text) as? NativeScrollIndicatorHorizontalScrollView ?: return null
                        if (host.isLayoutRequested || text.isLayoutRequested || text.width != expectedWidth ||
                            host.scrollX != expectedOffset || !host.clipIndicatorContentToBottomPadding || host.paddingBottom <= 0 ||
                            !host.canScrollHorizontally(1) || !host.canScrollHorizontally(-1)) return null
                        val visible = Rect()
                        if (!view.getLocalVisibleRect(visible) || visible != Rect(0, 0, view.width, view.height)) return null
                        val pane = gutterWindowBounds(view)
                        val gutter = gutterWindowBounds(host).apply {
                            top = bottom - host.paddingBottom
                            offset(-pane.left, -pane.top)
                        }
                        val paper = Rect(view.width / 2 - 8, gutter.bottom + 12, view.width / 2 + 8, gutter.bottom + 28)
                        if (!visible.contains(gutter) || !visible.contains(paper)) return null
                        return GutterWindow(pane, gutter, paper, host.scrollX, text.width, text.text.toString(), settings.paper)
                    }

                    try {
                        scenario.onActivity { activity ->
                            owner = activity
                            view = NativeReaderTextView(activity, scope,
                                NativeReaderTextCallbacks({ _, _ -> }, {}, { _, _ -> }, { _, _, _ -> }))
                            mounted = view
                            val palette = NativeReaderTheme.palette(activity, appearance).copy(muted = ink)
                            val foregroundRange = AllDocAppearance.foregroundBackground(
                                NativeControlStyle(palette).palette, ink).paintedTextSurface
                            val hasGrain = foregroundRange != 0L && foregroundRange != textSurfaceRange(ink)
                            report.put("appForegroundHasGrain", hasGrain)
                            assertTrue("The resolved app foreground must have grain", hasGrain)
                            view.applyAppPalette(palette)
                            activity.setContentView(FrameLayout(activity).apply {
                                isForceDarkAllowed = false
                                addView(view, FrameLayout.LayoutParams(activity.readerDp(280), activity.readerDp(200)))
                            })
                            bind(off)
                        }
                        await(scenario, "the overflowing Markdown code row") {
                            textRow(view, "GutterWitness")?.let { text ->
                                horizontalParent(text)?.let { host ->
                                    !view.hasPendingAdapterUpdates() && !host.isLayoutRequested && !text.isLayoutRequested &&
                                        text.layoutParams.width == text.width && text.width > host.width && host.canScrollHorizontally(1)
                                }
                            } == true
                        }
                        scenario.onActivity {
                            val row = requireNotNull(textRow(view, "GutterWitness"))
                            val host = requireNotNull(horizontalParent(row))
                            expectedWidth = row.width
                            expectedOffset = view.context.readerDp(40)
                            host.scrollTo(expectedOffset, 0)
                            assertEquals("Place the same nonzero horizontal offset once", expectedOffset, host.scrollX)
                        }
                        var initial: GutterWindow? = null
                        var initialThumb: List<Int>? = null
                        var initialThumbBounds: Rect? = null
                        var initialThumbInterior: Rect? = null
                        for ((label, paper) in listOf("paper-off" to false, "paper-on" to true, "paper-off-again" to false)) {
                            val next = off.copy(paper = paper)
                            val evidence = JSONObject().put("phase", label).put("paper", paper)
                            phases.put(evidence)
                            scenario.onActivity { bind(next) }
                            var priorPlacement: GutterWindow? = null
                            await(scenario, "settled code width and scroll offset for $label") {
                                val placement = frame(owner)
                                val stable = placement != null && placement == priorPlacement
                                priorPlacement = placement
                                stable
                            }
                            val until = caseDeadline.conditionDeadline(6_000)
                            while (true) {
                                caseDeadline.check(until)
                                lateinit var observed: GutterWindow
                                val bitmap = copyOwnedCommittedReaderWindow(scenario, view, label, GutterWindow::pane,
                                    SystemClock.uptimeMillis() + minOf(3_000L, until - SystemClock.elapsedRealtime())) { activity ->
                                    frame(activity)?.also { observed = it }
                                }
                                try {
                                    val page = gutterPixels(bitmap, observed.paper)
                                    val pageLevels = page.map(Color::red).toSet()
                                    val base = DocumentColors.palette(next).background
                                    val ready = if (paper) page.all { gutterNear(it, base, 12) } && pageLevels.size >= 4 &&
                                        pageLevels.max() - pageLevels.min() >= 6 else page.all { gutterNear(it, base, 1) }
                                    if (!ready) continue

                                    val png = File(directory, "$label.png")
                                    check(png.createNewFile())
                                    png.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                                    evidence.put("png", png.name).put("pngSha256", gutterSha256(png.inputStream()))
                                        .put("scrollX", observed.scrollX).put("contentWidth", observed.contentWidth)
                                        .put("gutter", observed.gutter.flattenToString())
                                        .put("paneInWindow", observed.pane.flattenToString())
                                        .put("paperSample", observed.paper.flattenToString()).put("paperLevels", pageLevels.size)
                                    caseDeadline.check(until)
                                    assertEquals(paper, observed.paperOn)
                                    initial?.let { assertEquals("Source, scroll offset or bounds changed", it, observed.copy(paperOn = false)) }
                                    initial = initial ?: observed

                                    val bounds = readerThumbInkBounds(bitmap, observed.gutter, ink)
                                    val inset = bounds.height().coerceAtLeast(3)
                                    val middle = initialThumbInterior ?: Rect(
                                        bounds.left + inset, bounds.centerY(), bounds.right - inset, bounds.centerY() + 1)
                                    evidence.put("thumbInkBounds", bounds.flattenToString()).put("thumbInterior", middle.flattenToString())
                                    assertTrue("Missing opaque-ink thumb interior", middle.width() >= 8)
                                    val exposed = Rect(observed.gutter.centerX(), middle.top,
                                        observed.gutter.centerX() + 16, middle.bottom)
                                    assertTrue("The gutter control must lie outside the thumb",
                                        observed.gutter.contains(exposed) && exposed.left >= bounds.right + 4)
                                    val codeOverlay = (DocumentColors.palette(next).foreground and 0x00ffffff) or 0x0f000000
                                    for (x in exposed.left until exposed.right) {
                                        val underlay = if (paper) PaperTexture.pixel(base, x, exposed.top, next.paperRoughness, base) else base
                                        val expected = ColorUtils.compositeColors(codeOverlay, underlay)
                                        assertTrue("The exposed gutter must show only the code underlay at x=$x",
                                            gutterNear(bitmap.getPixel(x, exposed.top), expected, 2))
                                    }
                                    evidence.put("uncoveredGutterSample", exposed.flattenToString())
                                    val thumb = gutterPixels(bitmap, middle)
                                    assertTrue("Thumb interior is outside the opaque app ink range", thumb.all { gutterNear(it, ink, 12) })
                                    val red = thumb.map(Color::red)
                                    assertTrue("No foreground grain inside the actual gutter thumb", red.max() - red.min() >= 3)
                                    initialThumbBounds?.let { expected ->
                                        assertTrue("Thumb moved between paper states",
                                            abs(expected.left - bounds.left) <= 1 && abs(expected.right - bounds.right) <= 1 &&
                                                expected.top == bounds.top && expected.bottom == bounds.bottom)
                                    }
                                    initialThumb?.let { expected ->
                                        assertTrue("Thumb grain changed with document paper",
                                            expected.size == thumb.size && thumb.indices.all { gutterNear(thumb[it], expected[it], 1) })
                                    }
                                    initialThumbBounds = initialThumbBounds ?: bounds
                                    initialThumbInterior = initialThumbInterior ?: middle
                                    initialThumb = initialThumb ?: thumb
                                    evidence.put("thumbRedSpan", red.max() - red.min()).put("status", "passed")
                                    break
                                } finally { bitmap.recycle() }
                            }
                        }
                    } finally { scenario.onActivity { mounted?.dispose() } }
                }
            } finally { scope.cancel() }
            report.put("status", "passed")
        } catch (error: Throwable) {
            failure = error
            report.put("error", error.toString())
            throw error
        } finally {
            try {
                val partial = File(directory, "report.json.part")
                partial.writeText(report.toString(2))
                check(partial.renameTo(File(directory, "report.json")))
            } catch (writeFailure: Throwable) {
                failure?.addSuppressed(writeFailure) ?: throw writeFailure
            }
        }
    }

    private data class GutterWindow(val pane: Rect, val gutter: Rect, val paper: Rect, val scrollX: Int,
        val contentWidth: Int, val source: String, val paperOn: Boolean)

    private fun gutterWindowBounds(view: View): Rect {
        val at = IntArray(2).also(view::getLocationInWindow)
        return Rect(at[0], at[1], at[0] + view.width, at[1] + view.height)
    }

    private fun gutterPixels(image: Bitmap, bounds: Rect): List<Int> =
        IntArray(bounds.width() * bounds.height()).also {
            image.getPixels(it, 0, bounds.width(), bounds.left, bounds.top, bounds.width(), bounds.height())
        }.toList()

    private fun gutterNear(pixel: Int, reference: Int, tolerance: Int): Boolean =
        Color.alpha(pixel) == 255 && (0..16 step 8).all { shift ->
            abs((pixel ushr shift and 255) - (reference ushr shift and 255)) <= tolerance
        }

    private fun readerThumbInkBounds(image: Bitmap, gutter: Rect, ink: Int): Rect {
        val bounds = Rect()
        for (y in gutter.top until gutter.bottom) for (x in gutter.left until gutter.right) {
            if (gutterNear(image.getPixel(x, y), ink, 32)) bounds.union(x, y, x + 1, y + 1)
        }
        assertFalse("Missing dark app ink in the actual bottom gutter", bounds.isEmpty)
        return bounds
    }

    private fun gutterSha256(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        input.use {
            val bytes = ByteArray(8192)
            while (true) {
                val size = it.read(bytes)
                if (size < 0) break
                digest.update(bytes, 0, size)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    @Test fun embeddedLabelFocusKeepsTallViewportAndOwnsItsShortcutsUntilFindOrDismiss() {
        val flow = MarkdownDocument.parse("Before\n\n```dot\ndigraph { label=\"Visible\" }\n```\n\nAfter")
        val state = NativeReaderTextState(403, flow.plainText, flow, false, TextPosition(), Color.BLACK, Color.WHITE, "", true)
        var canonicalSelection = false
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        lateinit var view: NativeReaderTextView
        lateinit var image: MarkdownLabelImage
        fun key(code: Int) {
            val now = SystemClock.uptimeMillis()
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                view.dispatchKeyEvent(KeyEvent(now, now, action, code, 0, KeyEvent.META_CTRL_ON))
            }
        }
        launchReaderTestActivity().use { scenario ->
            try {
                scenario.onActivity { activity ->
                    view = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks({ _, _ -> }, {}, { _, _ -> },
                        { _, _, _ -> }, onSelectionInteraction = { _, active, _ -> canonicalSelection = active })) { _, _, _, _ ->
                        DiagramGraphic("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"50\" height=\"800\"/>", 50f, 800f)
                    }
                    activity.setContentView(FrameLayout(activity).apply { addView(view, FrameLayout.LayoutParams(320, 240)) })
                    view.bind(state)
                }
                await(scenario, "tall DOT image") {
                    all(view).filterIsInstance<MarkdownLabelImage>().singleOrNull()?.let {
                        image = it
                        it.drawable != null && it.height > 700 && !view.isLayoutRequested
                    } == true
                }
                scenario.onActivity {
                    view.scrollBy(0, 400)
                    val visible = Rect()
                    assertTrue(image.getLocalVisibleRect(visible) && visible.top > 0)
                    val hit = requireNotNull(image.bitmapPoint(visible.exactCenterX(), visible.exactCenterY()))
                    val box = TextBox(0, 1, hit.x - .02f, hit.y - .01f, hit.x + .02f, hit.y + .01f)
                    val page = PageText("V", listOf(box), glyphs = listOf(box))
                    val word = requireNotNull(nativePageWordSelection(0, page, hit))
                    image.accept(word, hit)
                    assertSame(image, view.findFocus())
                    val afterFocus = Rect()
                    image.getLocalVisibleRect(afterFocus)
                    assertEquals(visible, afterFocus)
                    val actionBounds = Rect().also(image::selectionBounds)
                    assertTrue(!actionBounds.isEmpty && visible.contains(actionBounds) && actionBounds.height() < visible.height())
                    key(KeyEvent.KEYCODE_A)
                    assertTrue(image.hasLabelSelection)
                    assertFalse(canonicalSelection)
                    key(KeyEvent.KEYCODE_C)
                    assertFalse(image.hasLabelSelection)
                    assertFalse(canonicalSelection)
                    image.accept(word, hit)
                    // This fixture injects its tall raster. Install a positive request witness at the same row boundary.
                    image.requestLabels = { error("Find must retire this selection request") }
                    var cancelled = false
                    val cancel = image.cancelRequest
                    image.cancelRequest = { cancelled = true; cancel?.invoke() }
                    assertNotNull(image.requestLabels)
                    view.bind(state.copy(searching = true))
                    assertFalse(image.hasLabelSelection)
                    assertTrue(cancelled)
                    assertNull(image.requestLabels)
                    view.bind(state)
                    view.requestFocus()
                    key(KeyEvent.KEYCODE_A)
                    assertTrue(canonicalSelection)
                }
            } finally {
                scenario.onActivity { view.dispose() }
                scope.cancel()
            }
        }
    }

    @Test fun recoveredTypographyUsesActualBaselinesAndPreservesCanonicalSource() {
        data class Sample(val marker: String, val source: String, val flow: MarkdownDocument?,
            val sizeSp: Float, val lineSp: Float, val heading: Boolean = false, val horizontal: Boolean = false,
            val projected: Boolean = false)
        fun rich(marker: String, markup: String, size: Float, line: Float, heading: Boolean = false,
            horizontal: Boolean = false, projected: Boolean = false): Sample {
            val flow = MarkdownDocument.parse(markup)
            return Sample(marker, flow.plainText, flow, size, line, heading, horizontal, projected)
        }
        // Parse on the instrumentation worker; the real reader still prepares and binds its own rows.
        val samples = listOf(
            Sample("BodyWitness", "BodyWitness first line\nSecond body line with authored spaces  ", null, 16f, 24f),
            rich("H1Witness", "# H1Witness " + "a deliberately long heading ".repeat(8), 30f, 36f, heading = true),
            rich("H2Witness", "## H2Witness " + "a deliberately long heading ".repeat(8), 28f, 36f, heading = true),
            rich("H3Witness", "### H3Witness " + "a deliberately long heading ".repeat(8), 24f, 30f, heading = true),
            rich("H4Witness", "#### H4Witness " + "a deliberately long heading ".repeat(8), 20f, 26f, heading = true),
            rich("CodeWitness", "```text\nCodeWitness first line  \nSecond code line\n```", 14f, 20f, horizontal = true),
            rich("TableWitness", "| Name | Value |\n|---|---|\n| TableWitness | Second cell |\n", 14f, 20f,
                horizontal = true, projected = true),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        lateinit var view: NativeReaderTextView
        launchReaderTestActivity().use { scenario ->
            try {
                scenario.onActivity { activity ->
                    view = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks({ _, _ -> }, {}, { _, _ -> }, { _, _, _ -> }))
                    val host = FrameLayout(activity)
                    host.addView(view, FrameLayout.LayoutParams(minOf(activity.resources.displayMetrics.widthPixels, activity.readerDp(320)), activity.readerDp(500)))
                    activity.setContentView(host)
                }
                for ((index, sample) in samples.withIndex()) {
                    caseDeadline.check()
                    scenario.onActivity {
                        view.bind(NativeReaderTextState(100L + index, sample.source, sample.flow, false, TextPosition(), Color.BLACK, Color.WHITE, "", true))
                    }
                    await(scenario, "settled ${sample.marker} native layout") {
                        val row = textRow(view, sample.marker)
                        val layout = row?.layout
                        val projected = !sample.projected || (row?.text as? Spanned)?.let {
                            it.getSpans(0, it.length, ReplacementSpan::class.java).isNotEmpty()
                        } == true
                        projected && row != null && layout != null && layout.lineCount >= 2 && !view.isLayoutRequested && !row.isLayoutRequested
                    }
                    scenario.onActivity {
                        val row = requireNotNull(textRow(view, sample.marker))
                        assertTrue("${sample.marker}: the actual row uses the shared native text component", row is NativeText)
                        val glyphSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sample.sizeSp, row.resources.displayMetrics)
                        val lineHeight = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sample.lineSp, row.resources.displayMetrics)
                        assertEquals("${sample.marker}: actual glyph size", glyphSize, row.textSize, 1f)
                        assertEquals("${sample.marker}: native line-height contract", lineHeight, row.lineHeight.toFloat(), 1.5f)
                        val layout = requireNotNull(row.layout)
                        for (line in 1 until layout.lineCount) assertEquals("${sample.marker}: painted baseline spacing",
                            lineHeight, (layout.getLineBaseline(line) - layout.getLineBaseline(line - 1)).toFloat(), 1.5f)
                        if (sample.heading) {
                            assertTrue(row.isAccessibilityHeading)
                            assertTrue(row.typeface.isBold)
                        } else assertFalse(row.isAccessibilityHeading)
                        if (sample.horizontal) {
                            assertEquals(row.context.readerDp(10), row.paddingLeft)
                            assertEquals(row.context.readerDp(10), row.paddingRight)
                            val scroll = requireNotNull(horizontalParent(row))
                            val listAt = IntArray(2).also(view::getLocationOnScreen)
                            val scrollAt = IntArray(2).also(scroll::getLocationOnScreen)
                            assertEquals("Code/table backing has its own outer margin", view.context.readerDp(22), scrollAt[0] - listAt[0])
                            assertTrue(scroll is NativeScrollIndicatorHorizontalScrollView)
                            assertTrue("Code/table text must remain above the shared thumb gutter",
                                row.bottom <= scroll.height - scroll.paddingBottom)
                            assertTrue(scroll.paddingBottom >= ReverbDesign.appearance.scrollIndicator
                                .horizontalContentGutterPx(scroll.resources.displayMetrics.density))
                        } else {
                            assertEquals(row.context.readerDp(22), row.paddingLeft)
                            assertEquals(row.context.readerDp(22), row.paddingRight)
                        }
                        if (!sample.projected) assertEquals("Styling must not insert or trim canonical characters", sample.source, row.text.toString())
                        view.search(sample.marker)
                    }
                    await(scenario, "canonical ${sample.marker} search coordinate") {
                        view.selectedSearchOffset() == sample.source.indexOf(sample.marker)
                    }
                }
            } finally {
                scenario.onActivity { view.dispose() }
                scope.cancel()
            }
        }
    }

    @Test fun proseBlockSpacingKeepsTypographySearchAndPlainTextRebinding() {
        val flow = MarkdownDocument.parse("# HGap<br>H2\n\nBGap<br>B2\n\nTail")
        val canonical = "HGap\nH2\n\nBGap\nB2\n\nTail"
        assertEquals(canonical, flow.plainText)
        assertEquals(listOf("HGap\nH2", "BGap\nB2", "Tail"), flow.blocks.map { it.content.text })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        lateinit var view: NativeReaderTextView
        fun sp(row: TextView, value: Float) = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP, value, row.resources.displayMetrics)
        fun top(row: TextView) = IntArray(2).also(row::getLocationOnScreen)[1]
        launchReaderTestActivity().use { scenario ->
            try {
                scenario.onActivity { activity ->
                    view = NativeReaderTextView(activity, scope,
                        NativeReaderTextCallbacks({ _, _ -> }, {}, { _, _ -> }, { _, _, _ -> }))
                    activity.setContentView(view)
                }
                for (zoom in listOf(1f, 2f)) {
                    caseDeadline.check()
                    scenario.onActivity {
                        view.bind(NativeReaderTextState(300, canonical, flow, false,
                            TextPosition(zoom = zoom), Color.BLACK, Color.WHITE, "", true))
                    }
                    await(scenario, "prose block spacing at zoom $zoom") {
                        val heading = textRow(view, "HGap")
                        val paragraph = textRow(view, "BGap")
                        val tail = textRow(view, "Tail")
                        heading != null && paragraph != null && tail != null &&
                            listOf(heading, paragraph, tail).all { it.layout != null && !it.isLayoutRequested } &&
                            !view.isLayoutRequested && kotlin.math.abs(heading.textSize - sp(heading, 30f * zoom)) <= 1f
                    }
                    scenario.onActivity {
                        val heading = requireNotNull(textRow(view, "HGap"))
                        val paragraph = requireNotNull(textRow(view, "BGap"))
                        val tail = requireNotNull(textRow(view, "Tail"))
                        assertEquals("Generated separators are spacing, not heading glyph lines", "HGap\nH2", heading.text.toString())
                        assertEquals("Generated separators are spacing, not body glyph lines", "BGap\nB2", paragraph.text.toString())
                        assertEquals("Tail", tail.text.toString())
                        assertTrue(heading.isAccessibilityHeading)
                        assertTrue(heading.typeface.isBold)
                        assertFalse(paragraph.isAccessibilityHeading)
                        for ((row, size, line) in listOf(Triple(heading, 30f, 36f), Triple(paragraph, 16f, 24f))) {
                            assertTrue("Prose still uses the shared text component", row is NativeText)
                            assertEquals("Glyph size is preserved at zoom $zoom", sp(row, size * zoom), row.textSize, 1f)
                            val expectedLine = sp(row, line * zoom)
                            assertEquals("Line height is independent of the block gap", expectedLine, row.lineHeight.toFloat(), 1.5f)
                            val layout = requireNotNull(row.layout)
                            assertTrue("Authored internal line break remains", layout.lineCount >= 2)
                            for (index in 1 until layout.lineCount) assertEquals("Actual baseline spacing at zoom $zoom",
                                expectedLine, (layout.getLineBaseline(index) - layout.getLineBaseline(index - 1)).toFloat(), 1.5f)
                        }
                        assertEquals("Actual heading-to-body gap", sp(heading, 16f * zoom),
                            (top(paragraph) - top(heading) - heading.height).toFloat(), 1.5f)
                        assertEquals("Actual paragraph-to-paragraph gap", sp(paragraph, 12f * zoom),
                            (top(tail) - top(paragraph) - paragraph.height).toFloat(), 1.5f)
                        view.search("H2\n\nBGap")
                    }
                    await(scenario, "canonical cross-block search at zoom $zoom") {
                        view.selectedSearchOffset() == canonical.indexOf("H2\n\nBGap")
                    }
                }
                // At zoom two the real reader's target is 600: the two-character
                // generated boundary splits into a content chunk and a separator-only row.
                val longHeading = "GapBoundary" + "x".repeat(600 - "GapBoundary".length)
                val boundaryFlow = MarkdownDocument.parse("# $longHeading\n\nTailGap")
                scenario.onActivity {
                    view.bind(NativeReaderTextState(302, boundaryFlow.plainText, boundaryFlow, false,
                        TextPosition(zoom = 2f), Color.BLACK, Color.WHITE, "", true))
                }
                await(scenario, "long prose boundary prepared") {
                    view.adapter?.itemCount == 3 && textRow(view, "GapBoundary")?.layout != null
                }
                scenario.onActivity { view.scrollToPosition(1) }
                await(scenario, "attached separator-only row") {
                    view.findViewHolderForAdapterPosition(1)?.itemView?.let { item ->
                        val params = item.layoutParams as ViewGroup.MarginLayoutParams
                        item.height == 0 && params.bottomMargin > 0 &&
                            !item.isLayoutRequested && !view.isLayoutRequested
                    } == true
                }
                scenario.onActivity {
                    val holder = requireNotNull(view.findViewHolderForAdapterPosition(1))
                    val row = all(holder.itemView).filterIsInstance<TextView>().single()
                    assertEquals("", row.text.toString())
                    assertEquals("A separator does not keep a native glyph line", 0, holder.itemView.measuredHeight)
                    assertEquals(0, holder.itemView.height)
                    assertEquals(sp(row, 32f),
                        (holder.itemView.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin.toFloat(), 1.5f)
                    assertFalse("An empty spacer is not a heading", row.isAccessibilityHeading)
                    assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, row.importantForAccessibility)
                    val emptyInfo = row.createAccessibilityNodeInfo()
                    try {
                        assertFalse("A spacer cannot start a text selection", emptyInfo.actionList.any {
                            it.id == android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_SELECTION
                        })
                    } finally { emptyInfo.recycle() }

                    // Exercise the production rebind on this exact owned holder. This is
                    // explicit adapter rebinding, not a claim that RecyclerView recycled it.
                    @Suppress("UNCHECKED_CAST")
                    val adapter = requireNotNull(view.adapter) as
                        androidx.recyclerview.widget.RecyclerView.Adapter<androidx.recyclerview.widget.RecyclerView.ViewHolder>
                    val originalPosition = holder.bindingAdapterPosition
                    assertEquals(1, originalPosition)
                    try {
                        adapter.bindViewHolder(holder, 2)
                        assertEquals("TailGap", row.text.toString())
                        val rebound = holder.itemView.layoutParams as ViewGroup.MarginLayoutParams
                        assertEquals(ViewGroup.LayoutParams.WRAP_CONTENT, rebound.height)
                        assertEquals(0, rebound.bottomMargin)
                        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO, row.importantForAccessibility)
                        assertFalse(row.isAccessibilityHeading)
                        val textInfo = row.createAccessibilityNodeInfo()
                        try {
                            assertTrue("The ordinary row regains text-selection semantics", textInfo.actionList.any {
                                it.id == android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_SELECTION
                            })
                        } finally { textInfo.recycle() }
                    } finally {
                        // Restore this attached row before another layout or failure cleanup.
                        adapter.bindViewHolder(holder, originalPosition)
                    }
                }
                val plain = "PlainGap\n\nEnd"
                scenario.onActivity { view.bind(state(301, plain, "")) }
                await(scenario, "plain text after semantic prose spacing") {
                    textRow(view, "PlainGap")?.let { row ->
                        row.text.toString() == plain && row.layout != null &&
                            !row.isLayoutRequested && !view.isLayoutRequested
                    } == true
                }
                scenario.onActivity {
                    val row = requireNotNull(textRow(view, "PlainGap"))
                    assertEquals("Plain-text authored blank line remains", plain, row.text.toString())
                    assertEquals(3, requireNotNull(row.layout).lineCount)
                    assertFalse("Heading semantics must not leak to plain text", row.isAccessibilityHeading)
                    assertNotEquals("Plain text remains accessible", View.IMPORTANT_FOR_ACCESSIBILITY_NO, row.importantForAccessibility)
                    val item = requireNotNull(view.findContainingItemView(row))
                    val params = item.layoutParams as ViewGroup.MarginLayoutParams
                    assertEquals("The rebound text row is not a collapsed separator", ViewGroup.LayoutParams.WRAP_CONTENT, params.height)
                    assertEquals("Semantic block margin must not leak to plain text", 0, params.bottomMargin)
                    assertEquals(sp(row, 16f), row.textSize, 1f)
                    val layout = requireNotNull(row.layout)
                    for (index in 1 until layout.lineCount) assertEquals("Authored blank line keeps body leading",
                        sp(row, 24f), (layout.getLineBaseline(index) - layout.getLineBaseline(index - 1)).toFloat(), 1.5f)
                    view.search("End")
                }
                await(scenario, "plain-text search coordinate after rebinding") {
                    view.selectedSearchOffset() == plain.indexOf("End")
                }
            } finally {
                scenario.onActivity { view.dispose() }
                scope.cancel()
            }
        }
    }

    @Test fun codeBackingAndSectionBreakPaintRecoveredTreatmentsWithoutLeakingIntoBody() {
        val code = MarkdownDocument.parse("```text\nCodePaint first line\nSecond line\n```")
        val divider = MarkdownDocument.parse("---")
        val body = MarkdownDocument.parse("Body after rule")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        lateinit var view: NativeReaderTextView
        launchReaderTestActivity().use { scenario ->
            fun bind(flow: MarkdownDocument) = scenario.onActivity {
                view.bind(NativeReaderTextState(200, flow.plainText, flow, false, TextPosition(), Color.BLACK, Color.WHITE, "", true))
            }
            try {
                scenario.onActivity { activity ->
                    view = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks({ _, _ -> }, {}, { _, _ -> }, { _, _, _ -> }))
                    activity.setContentView(view)
                }
                bind(code)
                await(scenario, "painted code backing") { textRow(view, "CodePaint")?.let { it.layout != null && !it.isLayoutRequested && !view.isLayoutRequested } == true }
                scenario.onActivity {
                    val row = requireNotNull(textRow(view, "CodePaint"))
                    assertEquals(code.plainText, row.text.toString())
                    assertTrue(view.requestFocus())
                    val scroll = requireNotNull(horizontalParent(row))
                    val pixels = drawNativeView(scroll)
                    try {
                        val x = scroll.context.readerDp(2).coerceIn(0, pixels.width - 1)
                        for (fraction in listOf(.35f, .5f, .65f)) {
                            val color = pixels.getPixel(x, (pixels.height * fraction).toInt().coerceIn(0, pixels.height - 1))
                            assertEquals("The viewport backing is six-percent black over white", 240f, Color.red(color).toFloat(), 2f)
                            assertEquals(Color.red(color), Color.green(color)); assertEquals(Color.red(color), Color.blue(color))
                        }
                        assertTrue("The extra-small rounded corner remains outside the backing", Color.red(pixels.getPixel(0, 0)) >= 250)
                    } finally { pixels.recycle() }
                }
                bind(divider)
                await(scenario, "settled section break") {
                    all(view).filterIsInstance<TextView>().any { it.contentDescription == "Section break" && it.layout != null && !it.isLayoutRequested && !view.isLayoutRequested }
                }
                scenario.onActivity {
                    val row = all(view).filterIsInstance<TextView>().single { it.contentDescription == "Section break" }
                    assertEquals("A section rule keeps its canonical source coordinate", divider.plainText, row.text.toString())
                    val pixels = drawNativeView(row)
                    try {
                        val ink = paintedBounds(pixels)
                        assertNotNull("The rule must actually draw", ink)
                        assertTrue("The rule spans the full content width", requireNotNull(ink).width() >= row.width - row.paddingLeft - row.paddingRight - 2)
                        assertTrue("Rule thickness is one dp, without painted source characters", ink.height() <= row.context.readerDp(1) + 2)
                        assertEquals("The rule is positioned at one-third row height", row.height / 3f, ink.exactCenterY(), row.context.readerDp(2).toFloat())
                        val center = (row.paddingLeft + (row.width - row.paddingLeft - row.paddingRight) / 2).coerceIn(0, pixels.width - 1)
                        val darkness = (0 until pixels.height).sumOf { 255 - Color.red(pixels.getPixel(center, it)) }
                        assertEquals("One-dp quarter-ink rule preserves its antialiased coverage", 255f * .25f * row.resources.displayMetrics.density,
                            darkness.toFloat(), 4f)
                    } finally { pixels.recycle() }
                }
                bind(body)
                await(scenario, "body after rule") { textRow(view, "Body after rule")?.let { it.layout != null && !it.isLayoutRequested && !view.isLayoutRequested } == true }
                scenario.onActivity {
                    val row = requireNotNull(textRow(view, "Body after rule"))
                    assertNull("Section-break semantics must not leak into a rebound paragraph", row.contentDescription)
                    assertEquals(Color.BLACK, row.currentTextColor)
                    assertEquals(body.plainText, row.text.toString())
                    val pixels = drawNativeView(row)
                    try {
                        val ink = requireNotNull(paintedBounds(pixels))
                        assertTrue("Body glyphs must be visible after the transparent rule text", ink.height() > row.context.readerDp(3))
                        assertTrue("The section line must not remain behind body glyphs", longestPaintedRun(pixels) < row.width - row.paddingLeft - row.paddingRight - row.context.readerDp(8))
                    } finally { pixels.recycle() }
                }
            } finally {
                scenario.onActivity { view.dispose() }
                scope.cancel()
            }
        }
    }

    @Test fun searchStepsKeepCrossBlockHighlightsAndUntouchedLayout() {
        val compact = MarkdownDocument.parse("First needle, second needle\n\nUntouched keeper")
        val crossing = MarkdownDocument.parse("First Alpha\n\nBeta first\n\nMiddle paragraph\n\nSecond Alpha\n\nBeta second\n\nUntouched tail")
        val results = CopyOnWriteArrayList<Triple<Long, Int, Int>>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        lateinit var view: NativeReaderTextView
        fun row(marker: String) = requireNotNull(textRow(view, marker))
        fun highlightAlphas(row: TextView): List<Int> {
            val value = row.text as Spanned
            return value.getSpans(0, value.length, BackgroundColorSpan::class.java)
                .sortedBy(value::getSpanStart).map { Color.alpha(it.backgroundColor) }
        }
        fun assertCrossing(first: Boolean, alpha: Int) {
            for (marker in if (first) listOf("First Alpha", "Beta first") else listOf("Second Alpha", "Beta second")) {
                val displayed = row(marker)
                assertEquals("Every displayed part of the canonical hit has the same emphasis", listOf(alpha), highlightAlphas(displayed))
                assertEquals("Search emphasis preserves accessible document text", displayed.text.toString(),
                    displayed.createAccessibilityNodeInfo().text.toString())
            }
        }
        launchReaderTestActivity().use { scenario ->
            try {
                fun awaitRows(key: Long, selected: Int, vararg markers: String) = await(scenario, "settled search $key/$selected") {
                    results.lastOrNull() == Triple(key, selected, 2) && !view.isLayoutRequested &&
                        !view.hasPendingAdapterUpdates() && view.itemAnimator?.isRunning != true &&
                        markers.all { marker -> textRow(view, marker)?.let { it.layout != null && !it.isLayoutRequested } == true }
                }
                scenario.onActivity { activity ->
                    view = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks(
                        { _, _ -> }, {}, { _, _ -> }, { key, current, total -> results.add(Triple(key, current, total)) }))
                    activity.setContentView(view)
                    view.bind(NativeReaderTextState(71, compact.plainText, compact, false, TextPosition(),
                        Color.BLACK, Color.WHITE, "needle", true, searching = true))
                }
                awaitRows(71, 1, "First needle", "Untouched keeper")
                lateinit var untouched: TextView
                lateinit var retainedText: CharSequence
                lateinit var retainedLayout: android.text.Layout
                scenario.onActivity {
                    assertEquals(listOf(255, 102), highlightAlphas(row("First needle")))
                    untouched = row("Untouched keeper"); retainedText = untouched.text; retainedLayout = requireNotNull(untouched.layout)
                    val first = row("First needle")
                    val range = Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, 5)
                    }
                    assertTrue(first.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, range))
                    assertEquals(listOf(102, 255, 102), highlightAlphas(first))
                    assertEquals(compact.plainText.indexOf("needle"), view.selectedSearchOffset())
                    view.stepMatch(1)
                }
                awaitRows(71, 2, "First needle", "Untouched keeper")
                lateinit var selectedText: CharSequence
                lateinit var selectedLayout: android.text.Layout
                var resultCount = 0
                scenario.onActivity {
                    assertEquals(listOf(102, 255), highlightAlphas(row("First needle")))
                    assertSame("Unrelated row remains the same shared component", untouched, row("Untouched keeper"))
                    assertSame("Search navigation retains unrelated rich text", retainedText, untouched.text)
                    assertSame("Search navigation retains unrelated text layout", retainedLayout, untouched.layout)
                    selectedText = row("First needle").text; selectedLayout = requireNotNull(row("First needle").layout)
                    resultCount = results.size
                    view.stepMatch(0)
                }
                awaitRows(71, 2, "First needle", "Untouched keeper")
                scenario.onActivity {
                    assertEquals("Unchanged selection still publishes its callback", resultCount + 1, results.size)
                    assertSame("Unchanged selection retains selected text", selectedText, row("First needle").text)
                    assertSame("Unchanged selection retains selected layout", selectedLayout, row("First needle").layout)
                    resultCount = results.size
                    view.bind(NativeReaderTextState(71, compact.plainText, compact, false, TextPosition(),
                        Color.BLACK, Color.WHITE, "needle", false))
                    view.stepMatch(1)
                    assertEquals("Inactive navigation publishes nothing", resultCount, results.size)
                    view.bind(NativeReaderTextState(72, crossing.plainText, crossing, false, TextPosition(),
                        Color.BLACK, Color.WHITE, "Alpha\n\nBeta", true))
                }
                awaitRows(72, 1, "First Alpha", "Beta first")
                scenario.onActivity { assertCrossing(true, 255); view.scrollToPosition(3) }
                awaitRows(72, 1, "Second Alpha", "Beta second", "Untouched tail")
                scenario.onActivity {
                    assertCrossing(false, 102)
                    untouched = row("Untouched tail"); retainedText = untouched.text; retainedLayout = requireNotNull(untouched.layout)
                    view.stepMatch(1)
                }
                awaitRows(72, 2, "Second Alpha", "Beta second", "Untouched tail")
                scenario.onActivity {
                    assertCrossing(false, 255)
                    assertEquals(crossing.plainText.lastIndexOf("Alpha\n\nBeta"), view.selectedSearchOffset())
                    assertSame(untouched, row("Untouched tail"))
                    assertSame(retainedText, untouched.text); assertSame(retainedLayout, untouched.layout)
                    // Offscreen old rows may defer their bind until ordinary scrolling returns them.
                    view.scrollToPosition(0)
                }
                awaitRows(72, 2, "First Alpha", "Beta first")
                scenario.onActivity { assertCrossing(true, 102); view.stepMatch(1) }
                awaitRows(72, 1, "First Alpha", "Beta first")
                scenario.onActivity {
                    assertCrossing(true, 255)
                    assertEquals(crossing.plainText.indexOf("Alpha\n\nBeta"), view.selectedSearchOffset())
                    view.scrollToPosition(3)
                }
                awaitRows(72, 1, "Second Alpha", "Beta second")
                scenario.onActivity { assertCrossing(false, 102) }
            } finally {
                scenario.onActivity { view.dispose() }
                scope.cancel()
            }
        }
    }

    @Test fun inactiveEmptyFindReopenClearsPaintedMatchesAndKeepsEmptyBindsCheap() {
        val document = MarkdownDocument.parse("First Alpha\n\nBeta first\n\nSecond Alpha\n\nBeta second\n\nUntouched tail")
        val markers = listOf("First Alpha", "Beta first", "Second Alpha", "Beta second", "Untouched tail")
        val results = CopyOnWriteArrayList<Triple<Long, Int, Int>>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val searching = NativeReaderTextState(73, document.plainText, document, false, TextPosition(),
            Color.BLACK, Color.WHITE, "Alpha\n\nBeta", true, searching = true)
        val reopened = searching.copy(query = "")
        lateinit var view: NativeReaderTextView
        fun row(marker: String) = requireNotNull(textRow(view, marker))
        fun backgrounds(row: TextView): List<BackgroundColorSpan> = (row.text as Spanned).let {
            it.getSpans(0, it.length, BackgroundColorSpan::class.java).toList()
        }
        fun foregrounds(row: TextView): List<ForegroundColorSpan> = (row.text as Spanned).let {
            it.getSpans(0, it.length, ForegroundColorSpan::class.java).toList()
        }
        launchReaderTestActivity().use { scenario ->
            try {
                scenario.onActivity { activity ->
                    view = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks(
                        { _, _ -> }, {}, { _, _ -> }, { key, current, total -> results.add(Triple(key, current, total)) }))
                    activity.setContentView(view)
                    view.bind(searching)
                }
                await(scenario, "painted cross-block search before inactive clear") {
                    results.lastOrNull() == Triple(73L, 1, 2) && !view.isLayoutRequested &&
                        !view.hasPendingAdapterUpdates() && view.itemAnimator?.isRunning != true &&
                        markers.all { marker -> textRow(view, marker)?.let { it.layout != null && !it.isLayoutRequested } == true }
                }
                scenario.onActivity {
                    for ((index, marker) in markers.take(4).withIndex()) {
                        assertEquals("Both parts of each canonical hit are painted", 1, backgrounds(row(marker)).size)
                        assertEquals("Only the selected cross-block hit changes its ink", if (index < 2) 1 else 0,
                            foregrounds(row(marker)).size)
                    }
                    val retained = row("First Alpha")
                    val resultCount = results.size
                    view.bind(searching.copy(active = false))
                    view.bind(reopened.copy(active = false, searching = false))
                    assertSame("Inactive clearing keeps the actual retained row", retained, row("First Alpha"))
                    assertEquals("An inactive clear does not publish a search result", resultCount, results.size)
                    view.bind(reopened)
                }
                await(scenario, "empty reopened search after retained-row publication") {
                    results.lastOrNull() == Triple(73L, 0, 0) && !view.isLayoutRequested &&
                        !view.hasPendingAdapterUpdates() && view.itemAnimator?.isRunning != true &&
                        markers.all { marker -> textRow(view, marker)?.let { it.layout != null && !it.isLayoutRequested } == true }
                }
                lateinit var cleared: List<Triple<TextView, CharSequence, android.text.Layout>>
                var beforeNoOp = 0
                scenario.onActivity {
                    for (marker in markers) {
                        assertTrue("$marker loses stale search backgrounds", backgrounds(row(marker)).isEmpty())
                        assertTrue("$marker loses selected-match ink", foregrounds(row(marker)).isEmpty())
                        assertEquals(row(marker).text.toString(), row(marker).createAccessibilityNodeInfo().text.toString())
                    }
                    assertNull(view.selectedSearchOffset())
                    cleared = markers.map { marker -> row(marker).let { Triple(it, it.text, requireNotNull(it.layout)) } }
                    beforeNoOp = results.size
                    view.bind(reopened)
                    view.search("")
                    view.bind(reopened)
                }
                await(scenario, "unchanged empty projection remains settled") {
                    results.size == beforeNoOp + 1 && !view.isLayoutRequested &&
                        !view.hasPendingAdapterUpdates() && view.itemAnimator?.isRunning != true
                }
                scenario.onActivity {
                    for ((index, marker) in markers.withIndex()) {
                        assertSame("Empty rebinding retains the row", cleared[index].first, row(marker))
                        assertSame("Empty rebinding retains rich text", cleared[index].second, row(marker).text)
                        assertSame("Empty rebinding retains text layout", cleared[index].third, row(marker).layout)
                    }
                }
            } finally {
                scenario.onActivity { view.dispose() }
                scope.cancel()
            }
        }
    }

    @Test fun reentrantSearchResultCannotRevealAnObsoleteDocumentOrQuery() {
        val results = CopyOnWriteArrayList<Triple<Long, Int, Int>>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val distant = "old first\n" + "filler line\n".repeat(400) + "old second"
        lateinit var view: NativeReaderTextView
        var replaceOnStep = false
        var clearQueryOnStep = false
        launchReaderTestActivity().use { scenario ->
            try {
                scenario.onActivity { activity ->
                    view = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks(
                        { _, _ -> }, {}, { _, _ -> }, { key, current, total ->
                            results.add(Triple(key, current, total))
                            if (replaceOnStep && key == 81L && current == 2) {
                                replaceOnStep = false
                                view.bind(state(82, "replacement document", "replacement"))
                            } else if (clearQueryOnStep && key == 83L && current == 2) {
                                clearQueryOnStep = false
                                view.bind(state(83, distant, "absent query"))
                            }
                        }))
                    activity.setContentView(view)
                    view.bind(state(81, "old first\nold second", "old"))
                }
                await(scenario, "first source search") {
                    results.lastOrNull() == Triple(81L, 1, 2) && !view.isLayoutRequested &&
                        !view.hasPendingAdapterUpdates() && view.itemAnimator?.isRunning != true
                }
                scenario.onActivity { replaceOnStep = true; view.stepMatch(1) }
                await(scenario, "replacement source search") {
                    results.lastOrNull() == Triple(82L, 1, 1) && view.selectedSearchOffset() == 0 &&
                        textRow(view, "replacement document")?.layout != null && !view.isLayoutRequested &&
                        !view.hasPendingAdapterUpdates() && view.itemAnimator?.isRunning != true
                }
                scenario.onActivity {
                    assertFalse(replaceOnStep)
                    assertEquals("replacement document", requireNotNull(textRow(view, "replacement document")).text.toString())
                    view.bind(state(83, distant, "old"))
                }
                await(scenario, "distant original search") {
                    results.lastOrNull() == Triple(83L, 1, 2) && textRow(view, "old first")?.layout != null && !view.isLayoutRequested &&
                        !view.hasPendingAdapterUpdates() && view.itemAnimator?.isRunning != true
                }
                lateinit var originalViewport: TextPosition
                scenario.onActivity { originalViewport = view.captureViewport(); clearQueryOnStep = true; view.stepMatch(1) }
                await(scenario, "superseding query without matches") {
                    results.lastOrNull() == Triple(83L, 0, 0) && !view.isLayoutRequested &&
                        !view.hasPendingAdapterUpdates() && view.itemAnimator?.isRunning != true
                }
                scenario.onActivity {
                    assertFalse(clearQueryOnStep)
                    assertNull(view.selectedSearchOffset())
                    assertEquals("The obsolete next hit must not move the replacement no-match search", originalViewport, view.captureViewport())
                }
            } finally {
                scenario.onActivity { view.dispose() }
                scope.cancel()
            }
        }
    }

    @Test fun replacementDocumentPublishesOnlyItsOwnSearchResultsAndCanNavigateMatches() {
        val results = CopyOnWriteArrayList<Triple<Long, Int, Int>>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        lateinit var view: NativeReaderTextView
        launchReaderTestActivity().use { scenario ->
            try {
                scenario.onActivity { activity ->
                    view = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks(
                        onPosition = { _, _ -> }, onScrollEnd = {}, onLink = { _, _ -> },
                        onSearchResult = { key, current, total -> results.add(Triple(key, current, total)) },
                    ))
                    activity.setContentView(view)
                    view.bind(state(1, "old ".repeat(100_000), "old"))
                    view.bind(state(2, "new first\nnew second", "new"))
                }
                await { results.any { it == Triple(2L, 1, 2) } }
                assertTrue("Results from an invalidated document must not be published", results.none { it.first == 1L })
                scenario.onActivity { view.stepMatch(1) }
                await { results.contains(Triple(2L, 2, 2)) }
                scenario.onActivity { view.stepMatch(1) }
                await { results.lastOrNull() == Triple(2L, 1, 2) }
                scenario.onActivity {
                    assertTrue("The previous document must have bound rows", requireNotNull(view.adapter).itemCount > 0)
                    view.bind(state(3, "replacement ".repeat(100_000), "replacement"))
                    assertEquals("Displaced document rows must disappear before replacement preparation", 0,
                        requireNotNull(view.adapter).itemCount)
                }
                await { results.any { it.first == 3L && it.third == 10_000 } }
            } finally {
                scenario.onActivity { view.dispose() }
                scope.cancel()
            }
        }
    }

    private fun state(key: Long, text: String, query: String) = NativeReaderTextState(
        documentKey = key, text = text, markdown = null, loading = false, position = TextPosition(),
        foreground = Color.BLACK, background = Color.WHITE, query = query, active = true,
    )

    private fun await(condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (!condition()) {
            assertTrue("Timed out waiting for native text", SystemClock.uptimeMillis() < deadline)
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            Thread.sleep(10)
        }
    }

    private fun await(scenario: ActivityScenario<ReaderTestActivity>, label: String, condition: () -> Boolean) {
        val end = caseDeadline.conditionDeadline()
        while (true) {
            assertTrue("Timed out waiting for $label", SystemClock.elapsedRealtime() < end)
            caseDeadline.check(end)
            var ready = false
            scenario.onActivity { ready = condition() }
            caseDeadline.check(end)
            if (ready) return
            SystemClock.sleep(20)
        }
    }

    private fun all(view: View): List<View> = buildList {
        add(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) addAll(all(view.getChildAt(index)))
    }
    private fun textRow(view: View, marker: String): TextView? = all(view).filterIsInstance<TextView>().firstOrNull {
        it.isShown && marker in it.text && it.getGlobalVisibleRect(Rect())
    }
    private fun horizontalParent(view: View): HorizontalScrollView? {
        var parent = view.parent
        while (parent is View) {
            if (parent is HorizontalScrollView) return parent
            parent = parent.parent
        }
        return null
    }
    /** Native View.draw only; these assertions do not claim a captured device/window screenshot. */
    private fun drawNativeView(view: View): Bitmap {
        check(view.width > 0 && view.height > 0)
        return Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also {
            it.eraseColor(Color.WHITE)
            view.draw(Canvas(it))
        }
    }
    private fun paintedBounds(bitmap: Bitmap): Rect? {
        var left = bitmap.width; var right = -1; var top = bitmap.height; var bottom = -1
        for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) {
            if (Color.red(bitmap.getPixel(x, y)) < 250) {
                left = minOf(left, x); right = maxOf(right, x); top = minOf(top, y); bottom = maxOf(bottom, y)
            }
        }
        return if (right < left) null else Rect(left, top, right + 1, bottom + 1)
    }
    private fun longestPaintedRun(bitmap: Bitmap): Int {
        var longest = 0
        for (y in 0 until bitmap.height) {
            var run = 0
            for (x in 0 until bitmap.width) {
                run = if (Color.red(bitmap.getPixel(x, y)) < 250) run + 1 else 0
                longest = maxOf(longest, run)
            }
        }
        return longest
    }
}
