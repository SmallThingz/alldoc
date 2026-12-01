package app.smallthingz.alldoc.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Looper
import android.os.SystemClock
import android.text.Selection
import android.text.Spannable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.view.ViewCompat
import androidx.core.graphics.ColorUtils
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.recyclerview.widget.RecyclerView
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.engine.DiagramGraphic
import app.smallthingz.alldoc.engine.DiagramSvgPayload
import app.smallthingz.alldoc.engine.DiagramFontPlan
import app.smallthingz.alldoc.engine.DiagramFontPolicy
import app.smallthingz.alldoc.engine.DiagramFontOrigin
import app.smallthingz.alldoc.engine.DiagramTypefaceResolver
import app.smallthingz.alldoc.fonts.DocumentFontSnapshot
import app.smallthingz.alldoc.fonts.FontFaceMetadata
import app.smallthingz.alldoc.fonts.ManagedFontFace
import app.smallthingz.alldoc.engine.DiagramRenderer
import app.smallthingz.alldoc.engine.DiagramBackendIdentity
import app.smallthingz.alldoc.engine.DiagramLayoutBackend
import app.smallthingz.alldoc.engine.DiagramLayoutIdentity
import app.smallthingz.alldoc.engine.DiagramLayoutRequest
import app.smallthingz.alldoc.engine.DiagramLayoutResult
import app.smallthingz.alldoc.engine.DiagramLayoutSemantics
import app.smallthingz.alldoc.engine.DiagramSvgReuse
import app.smallthingz.alldoc.engine.DiagramTextDescription
import app.smallthingz.alldoc.engine.readDiagramTextDescription
import app.smallthingz.alldoc.state.TextPosition
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.ImageTreatment
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min
import smallthingz.ui.components.NativeMaterialButtonView
import smallthingz.ui.components.NativeSurfacePreset
import smallthingz.ui.components.NativeText
import smallthingz.ui.components.NativeGrainPreset
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.animation.view.ViewColorTransition
import smallthingz.ui.controls.ControlPalette
import smallthingz.ui.controls.textSurfaceForeground
import smallthingz.ui.scroll.NativeScrollIndicatorHorizontalScrollView
import smallthingz.ui.scroll.horizontalContentGutterPx
import smallthingz.ui.reverb.ReverbDesign

/** Real offline engines plus bounded owned failure/budget fixtures; no document files or shared state. */
class NativeMarkdownDiagramTest {

    @Test fun diagramMetadataUsesAppGrainWithDocumentContrastAndCopyableErrors() = readerCase("diagram-metadata-grain") { fixture ->
        awaitReaderArtworkTexture() // Off Main: idle UI does not qualify the shared async texture.
        val attempts = AtomicInteger()
        val diagnostic = "Owned plain error: A -> B\nExpected closing bracket."
        val value = markdown("mermaid", mermaid()).diagrams().single()
        lateinit var row: NativeMarkdownDiagramRow
        lateinit var source: TextView
        lateinit var canonical: CharSequence
        lateinit var flat: ControlPalette
        var previousClip: ClipData? = null
        var clipboardOwned = false
        fixture.onMain { activity ->
            fixture.root.removeView(fixture.view)
            source = TextView(activity).apply {
                text = SpannableString(value.source).apply {
                    setSpan(BackgroundColorSpan(Color.YELLOW), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            canonical = source.text
            row = NativeMarkdownDiagramRow(activity, fixture.scope,
                HorizontalScrollView(activity).apply { addView(source) }) { _, _, _, _ ->
                attempts.incrementAndGet()
                throw IOException(diagnostic)
            }
            flat = NativeControlStyle(NativeReaderTheme.palette(activity, AppTheme.DARK)).palette
                .copy(surfacePreset = NativeGrainPreset(0f, 0f))
            row.applyAppPalette(flat)
            fixture.root.addView(row, FrameLayout.LayoutParams(-1, -2))
            row.bind(344, value, false, false, 1f, Color.BLACK, Color.WHITE, true,
                ThemeSettings(ReadingMode.ORIGINAL), {}, {})
        }
        try {
            fixture.await("metadata failure settled") {
                visibleText(row).any { it.text.toString() == "Diagram could not be rendered." } && rowField(row, "job") == null
            }
            for (paper in listOf(false, true)) {
                val foreground = if (paper) Color.WHITE else Color.BLACK
                val background = if (paper) Color.BLACK else Color.WHITE
                fixture.onMain {
                    row.bind(344, value, false, false, 1f, foreground, background, true,
                        ThemeSettings(ReadingMode.ADAPTIVE, paper = paper), {}, {})
                    val disclosure = rowField(row, "detailsToggle") as NativeMaterialButtonView
                    if (disclosure.contentDescription.toString() == "Show diagram error details")
                        assertTrue(disclosure.performClick())
                    row.applyAppPalette(flat)
                }
                fixture.await("expanded error laid out") {
                    visibleText(row).any { it.text.toString() == diagnostic && it.width > 0 && it.height > 0 }
                }
                lateinit var labels: List<TextView>
                lateinit var flatPixels: List<IntArray>
                var revision: Any? = null
                var renders = 0
                fixture.onMain {
                    labels = listOf(rowField(row, "title") as TextView, rowField(row, "status") as TextView,
                        visibleText(row).single { it.text.toString() == diagnostic })
                }
                val expectedInk = ColorUtils.blendARGB(foreground, background, .28f)
                val inkMotion = NativeText::class.java.getDeclaredField("inkMotion").apply { isAccessible = true }
                var previousLayout: List<Int>? = null
                fixture.await("document label ink and layout settled before flat reference") {
                    val current = if (labels.all { label ->
                        label.isShown && label.isLaidOut && !label.isLayoutRequested && label.layout != null &&
                            label.width > 0 && label.height > 0 && label.currentTextColor == expectedInk &&
                            (inkMotion.get(label) as? ViewColorTransition)?.isInterpolating != true
                    }) labels.flatMap { listOf(it.left, it.top, it.right, it.bottom, it.layout.height) } else null
                    val stable = current != null && current == previousLayout
                    previousLayout = current
                    stable
                }
                fixture.onMain {
                    flatPixels = labels.map(::diagramMetadataPixels)
                    revision = rowField(row, "revision")
                    renders = attempts.get()
                    assertTrue(labels.last().isTextSelectable)
                    assertEquals("Plain diagnostic, no authored rich spans", diagnostic, labels.last().text.toString())
                }
                for (grain in listOf(.5f, 0f)) {
                    fixture.onMain { row.applyAppPalette(flat.copy(surfacePreset = NativeGrainPreset(0f, grain))) }
                    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                    fixture.onMain {
                        val ink = ColorUtils.blendARGB(foreground, background, .28f)
                        labels.forEachIndexed { index, label ->
                            assertEquals("Document contrast is independent of app colors/paper", ink, label.currentTextColor)
                            val actual = diagramMetadataPixels(label)
                            val original = flatPixels[index]
                            if (grain == 0f) assertArrayEquals("Exact flat glyph restoration", original, actual)
                            else {
                                val interior = original.indices.filter { original[it] == ink && Color.alpha(original[it]) == 255 }
                                assertTrue("Glyph-only opaque evidence", interior.size >= 8)
                                assertTrue("Title/status/error glyph must inherit foreground grain",
                                    interior.count { actual[it] != original[it] } >= 2)
                                original.indices.forEach { assertEquals("Coverage must remain unchanged",
                                    Color.alpha(original[it]), Color.alpha(actual[it])) }
                            }
                        }
                        assertEquals(revision, rowField(row, "revision"))
                        assertNull(rowField(row, "job"))
                        assertEquals("App grain must not retry rendering", renders, attempts.get())
                        assertSame("Authored source and spans remain untouched", canonical, source.text)
                        assertEquals(1, (source.text as Spanned).getSpans(0, 1, BackgroundColorSpan::class.java).size)
                    }
                }
            }
            fixture.onMain { activity ->
                val text = visibleText(row).single { it.text.toString() == diagnostic }
                val clipboard = activity.getSystemService(ClipboardManager::class.java)
                previousClip = clipboard.primaryClip
                check(previousClip?.let { clip -> (0 until clip.itemCount).all {
                    val item = clip.getItemAt(it); item.text != null && item.uri == null && item.intent == null
                } } != false) { "Fixture requires a restorable plain-text clipboard" }
                assertTrue(text.requestFocusFromTouch())
                Selection.setSelection(text.text as Spannable, 0, diagnostic.length)
                row.applyAppPalette(flat.copy(surfacePreset = NativeGrainPreset(0f, .5f)))
                assertEquals(0, text.selectionStart)
                assertEquals(diagnostic.length, text.selectionEnd)
                clipboardOwned = true
                assertTrue(text.onTextContextMenuItem(android.R.id.copy))
                assertEquals(diagnostic, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
                row.setActive(false)
                assertFalse(text.isEnabled)
                assertFalse(text.isFocused)
                assertSame(canonical, source.text)
            }
        } finally { fixture.cleanup { activity ->
            row.release(); fixture.root.removeView(row)
            if (clipboardOwned) {
                val clipboard = activity.getSystemService(ClipboardManager::class.java)
                val clip = clipboard.primaryClip
                if (clip?.itemCount == 1 && clip.getItemAt(0).let {
                    it.uri == null && it.intent == null && it.text?.toString() == diagnostic
                }) previousClip?.let(clipboard::setPrimaryClip) ?: clipboard.clearPrimaryClip()
            }
        } }
    }

    @Test fun authoredDiagramDescriptionStaysFlatSelectedAndSourcePairedAcrossAppGrain() = readerCase("diagram-description-no-control-grain") { fixture ->
        awaitReaderArtworkTexture() // Off Main: idle UI does not qualify the shared async texture.
        val value = markdown("mermaid", mermaid()).diagrams().single()
        val prose = "Authored description: North connects to South."
        val graphic = DiagramGraphic("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"16\" height=\"16\"><rect width=\"16\" height=\"16\" fill=\"#ff0000\"/></svg>",
            16f, 16f, DiagramTextDescription.Available(prose))
        val renders = AtomicInteger()
        lateinit var row: NativeMarkdownDiagramRow
        lateinit var flat: ControlPalette
        var previousClip: ClipData? = null
        var clipboardOwned = false
        fixture.onMain { activity ->
            fixture.root.removeView(fixture.view)
            row = NativeMarkdownDiagramRow(activity, fixture.scope,
                HorizontalScrollView(activity).apply { addView(TextView(activity).apply { text = value.source }) }) { _, _, _, signal ->
                signal.throwIfCanceled(); renders.incrementAndGet(); graphic
            }
            flat = NativeControlStyle(NativeReaderTheme.palette(activity, AppTheme.LIGHT)).palette
                .copy(surfacePreset = NativeGrainPreset(0f, 0f))
            row.applyAppPalette(flat)
            fixture.root.addView(row, FrameLayout.LayoutParams(-1, -2))
            row.bind(345, value, false, false, 1f, Color.WHITE, Color.BLACK, true,
                ThemeSettings(ReadingMode.ADAPTIVE, paper = true), {}, {})
        }
        try {
            fixture.await("owned description image") { visibleBitmap(row) != null && rowField(row, "job") == null }
            fixture.onMain { assertTrue(button(row, "Show diagram description").performClick()) }
            fixture.await("description laid out") { visibleText(row).any { it.text.toString() == prose && it.height > 0 } }
            val imageBefore = fixture.imagePixels(row)
            lateinit var description: TextView
            lateinit var pixels: IntArray
            lateinit var textIdentity: CharSequence
            lateinit var image: Bitmap
            var revision: Any? = null
            var count = 0
            fixture.onMain {
                description = visibleText(row).single { it.text.toString() == prose }
                assertTrue(description is NativeText)
                assertTrue(description.isTextSelectable)
            }
            val expectedInk = ColorUtils.blendARGB(Color.WHITE, Color.BLACK, .28f)
            val inkMotion = NativeText::class.java.getDeclaredField("inkMotion").apply { isAccessible = true }
            var previousLayout: List<Int>? = null
            fixture.await("authored description ink and layout settled before flat reference") {
                val current = if (description.isShown && description.isLaidOut && !description.isLayoutRequested &&
                    description.layout != null && description.width > 0 && description.height > 0 &&
                    description.currentTextColor == expectedInk &&
                    (inkMotion.get(description) as? ViewColorTransition)?.isInterpolating != true)
                    listOf(description.left, description.top, description.right, description.bottom, description.layout.height)
                else null
                val stable = current != null && current == previousLayout
                previousLayout = current
                stable
            }
            fixture.onMain {
                pixels = diagramMetadataPixels(description)
                textIdentity = description.text
                image = requireNotNull(visibleBitmap(row))
                revision = rowField(row, "revision"); count = renders.get()
            }
            for (grain in listOf(.5f, 0f)) {
                fixture.onMain { row.applyAppPalette(flat.copy(surfacePreset = NativeGrainPreset(0f, grain))) }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                fixture.onMain {
                    assertSame(textIdentity, description.text)
                    assertArrayEquals("Authored description never opts in to UI grain", pixels, diagramMetadataPixels(description))
                    assertSame(image, visibleBitmap(row))
                    assertEquals(revision, rowField(row, "revision"))
                    assertNull(rowField(row, "job")); assertEquals(count, renders.get())
                }
                assertArrayEquals("Authored diagram pixels unchanged", imageBefore, fixture.imagePixels(row))
            }
            fixture.onMain { activity ->
                val clipboard = activity.getSystemService(ClipboardManager::class.java)
                previousClip = clipboard.primaryClip
                check(previousClip?.let { clip -> (0 until clip.itemCount).all {
                    val item = clip.getItemAt(it); item.text != null && item.uri == null && item.intent == null
                } } != false) { "Fixture requires a restorable plain-text clipboard" }
                assertTrue(description.requestFocusFromTouch())
                Selection.setSelection(description.text as Spannable, 0, prose.length)
                row.applyAppPalette(flat.copy(surfacePreset = NativeGrainPreset(0f, .5f)))
                assertEquals(0, description.selectionStart); assertEquals(prose.length, description.selectionEnd)
                clipboardOwned = true
                assertTrue(description.onTextContextMenuItem(android.R.id.copy))
                assertEquals(prose, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
                assertEquals(prose, description.createAccessibilityNodeInfo().text.toString())
                assertEquals(View.ACCESSIBILITY_LIVE_REGION_NONE, description.accessibilityLiveRegion)
                assertTrue(button(row, "Hide diagram description").performClick())
                assertFalse(description.isFocused); assertEquals(View.GONE, description.visibility)
            }
        } finally { fixture.cleanup { activity ->
            row.release(); fixture.root.removeView(row)
            if (clipboardOwned) {
                val clipboard = activity.getSystemService(ClipboardManager::class.java)
                val clip = clipboard.primaryClip
                if (clip?.itemCount == 1 && clip.getItemAt(0).let {
                    it.uri == null && it.intent == null && it.text?.toString() == prose
                }) previousClip?.let(clipboard::setPrimaryClip) ?: clipboard.clearPrimaryClip()
            }
        } }
    }

    private fun diagramMetadataPixels(view: View): IntArray {
        check(view.width > 0 && view.height > 0)
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        try {
            view.draw(Canvas(bitmap))
            return IntArray(bitmap.width * bitmap.height).also { bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height) }
        } finally { bitmap.recycle() }
    }

    @Test fun diagramCommandsRetainAppPaintAcrossDocumentAndAdmissionChanges() = readerCase("diagram-command-paint") { fixture ->
        lateinit var row: NativeMarkdownDiagramRow
        lateinit var controls: ControlPalette
        val attempts = AtomicInteger()
        val toggles = AtomicInteger()
        val diagram = markdown("mermaid", mermaid()).diagrams().single()
        fixture.onMain { activity ->
            fixture.root.removeView(fixture.view)
            val source = HorizontalScrollView(activity).apply {
                addView(TextView(activity).apply { text = diagram.source })
            }
            row = NativeMarkdownDiagramRow(activity, fixture.scope, source) { _, _, _, _ ->
                attempts.incrementAndGet()
                throw IOException("Owned ordinary diagram failure")
            }
            controls = NativeControlStyle(NativeReaderTheme.palette(activity, AppTheme.DARK)).palette
            row.applyAppPalette(controls)
            fixture.root.addView(row, FrameLayout.LayoutParams(-1, -2))
            row.bind(301, diagram, false, false, 1f, Color.BLACK, Color.WHITE, true,
                ThemeSettings(ReadingMode.ORIGINAL), { toggles.incrementAndGet() }, {})
        }
        try {
            fixture.await("owned retryable diagram error") {
                visibleText(row).any { it.text.toString() == "Diagram could not be rendered." } &&
                    rowField(row, "job") == null
            }
            fixture.onMain { activity ->
                val commands = listOf(button(row, "Show source"), button(row, "Retry diagram"),
                    button(row, "Show diagram error details"))
                commands.forEach { assertDiagramCommandPaint(it, controls, true) }
                val revision = rowField(row, "revision")
                controls = NativeControlStyle(NativeReaderTheme.palette(activity, AppTheme.LIGHT)).palette
                row.applyAppPalette(controls)
                commands.forEach { assertDiagramCommandPaint(it, controls, true) }
                assertEquals("App paint must not retire the render", revision, rowField(row, "revision"))
                assertNull(rowField(row, "job"))
                assertEquals(1, attempts.get())

                // Opposite document paint/paper must not supply command colors or their preset.
                row.bind(301, diagram, false, false, 1f, Color.WHITE, Color.BLACK, false,
                    ThemeSettings(ReadingMode.ADAPTIVE, paper = true), { toggles.incrementAndGet() }, {})
                commands.forEach {
                    assertDiagramCommandPaint(it, controls, false)
                    assertFalse("Inactive commands reject ordinary click", it.performClick())
                }
                row.setActive(true)
                commands.forEach { assertDiagramCommandPaint(it, controls, true) }
                // Exercise the other bind ordering: previously disabled views rebound active.
                row.setActive(false)
                row.bind(301, diagram, false, false, 1f, Color.WHITE, Color.BLACK, true,
                    ThemeSettings(ReadingMode.ADAPTIVE, paper = true), { toggles.incrementAndGet() }, {})
                commands.forEach { assertDiagramCommandPaint(it, controls, true) }
                assertEquals(1, attempts.get())
                assertEquals(diagram.source, (row.sourceScroll.getChildAt(0) as TextView).text.toString())
                assertTrue(commands.first().performClick())
                assertEquals(1, toggles.get())
                assertTrue(commands.last().performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                assertEquals("Expanded", ViewCompat.getStateDescription(commands.last()).toString())
            }
        } finally { fixture.cleanup { row.release(); fixture.root.removeView(row) } }
    }

    @Test fun readerForwardsCommandPaletteWithoutRebuildingDiagramPixels() = readerCase("reader-diagram-command-palette") { fixture ->
        val flow = markdown("mermaid", mermaid())
        lateinit var dark: NativeReaderPalette
        lateinit var light: NativeReaderPalette
        fixture.onMain { activity ->
            dark = NativeReaderTheme.palette(activity, AppTheme.DARK)
            light = NativeReaderTheme.palette(activity, AppTheme.LIGHT)
            fixture.view.applyAppPalette(dark) // Before any holder exists.
        }
        fixture.bind(302, flow)
        fixture.awaitImage()
        fixture.onMain {
            val row = all(fixture.view).filterIsInstance<NativeMarkdownDiagramRow>().single()
            val command = button(row, "Show source")
            assertDiagramCommandPaint(command, NativeControlStyle(dark).palette, true)
            val bitmap = requireNotNull(visibleBitmap(row))
            val revision = rowField(row, "revision")
            val settings = rowField(row, "settings")
            val pixels = IntArray(bitmap.width * bitmap.height).also {
                bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            }
            fixture.view.applyAppPalette(light)
            assertSame(command, button(row, "Show source"))
            assertDiagramCommandPaint(command, NativeControlStyle(light).palette, true)
            assertSame("App theme retains the actual document raster", bitmap, visibleBitmap(row))
            assertEquals(revision, rowField(row, "revision"))
            assertEquals(settings, rowField(row, "settings"))
            assertNull(rowField(row, "job"))
            val after = IntArray(pixels.size).also {
                bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            }
            assertArrayEquals(pixels, after)
        }
        // Replacement/recycled holders must receive the current app palette on binding too.
        fixture.bind(303, flow)
        fixture.awaitImage()
        fixture.onMain {
            assertDiagramCommandPaint(button(fixture.view, "Show source"), NativeControlStyle(light).palette, true)
            assertTrue(button(fixture.view, "Show source").performClick())
        }
        fixture.await("unchanged canonical source") {
            visibleText(fixture.view).any { it.text.toString() == flow.diagrams().single().source }
        }
    }

    @Test fun ordinaryNativeLayoutsRenderVisibleContent() = readerCase("native-layout-visible") { fixture ->
        val context = fixture.root.context.applicationContext
        for ((engine, source) in listOf("mermaid" to mermaid(), "dot" to "digraph Owned { Start -> Complete; }")) {
            DiagramRenderer.render(context, source, engine, CancellationSignal()).use { graphic ->
                val bitmap = graphic.raster(320, CancellationSignal())
                try {
                    val pixels = IntArray(bitmap.width * bitmap.height)
                    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                    assertTrue("The ordinary request must produce visible $engine content", pixels.any { it != Color.WHITE })
                } finally { bitmap.recycle() }
            }
        }
    }

    @Test fun nativeMathFitsBesideSourceAndReflowsWithoutLosingInkOrInput() = readerCase("native-math-row") { fixture ->
        val flow = MarkdownDocument.parse("""
            Before the fraction.

            ```math
            \frac{1}{2}
            ```

            ```math
            \frac{1}
            ```

            After both fractions.
        """.trimIndent())
        fixture.onMain { fixture.view.layoutDirection = View.LAYOUT_DIRECTION_LTR }
        fixture.bind(1, flow)
        fixture.awaitImage()
        fixture.await("local malformed fraction status and following text") {
            visibleText(fixture.view).any { it.text.toString() == "Math could not be rendered." } &&
                visibleText(fixture.view).any { it.text.toString().contains("After both fractions.") }
        }
        lateinit var row: NativeMarkdownDiagramRow
        lateinit var image: ImageView
        lateinit var source: NativeMaterialButtonView
        lateinit var bitmap: Bitmap
        fun assertCompact(rtl: Boolean) {
            val imageBounds = bounds(image)
            val actionBounds = bounds(source)
            assertTrue("The raster and action must share one row", imageBounds.top < actionBounds.bottom &&
                actionBounds.top < imageBounds.bottom)
            assertTrue("The raster starts and the action ends the row", if (rtl) actionBounds.right <= imageBounds.left
                else imageBounds.right <= actionBounds.left)
            assertTrue(fullyVisible(image))
            assertTrue(fullyVisible(source))
            assertEquals(image.width, image.layoutParams.width)
            assertEquals(image.height, image.layoutParams.height)
            val viewport = image.parent as NativeScrollIndicatorHorizontalScrollView
            assertTrue(viewport.clipIndicatorContentToBottomPadding)
            assertEquals("Default thumb fits the pre-existing math bottom spacing", image.context.readerDp(12), viewport.paddingBottom)
            assertTrue("Compact and stacked math keep the image above the thumb gutter",
                image.bottom <= viewport.height - viewport.paddingBottom)
            assertTrue(source is NativeMaterialButtonView && source.isFocusable)
            val touchTarget = source.context.readerDp(48)
            assertTrue(source.width >= touchTarget && source.height >= touchTarget)
            val node = image.createAccessibilityNodeInfo()
            assertTrue(node.contentDescription.toString().startsWith("Math expression."))
            assertTrue(node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK &&
                it.label == "Select a visible word in the expression" })
            assertEquals(source.id, image.accessibilityTraversalBefore)
            assertFalse(visibleText(row).any { it.text.toString() == "Math expression" })
        }
        fixture.onMain {
            val rows = all(fixture.view).filterIsInstance<NativeMarkdownDiagramRow>()
            row = rows.single { visibleBitmap(it) != null }
            val failed = rows.single { it !== row }
            assertEquals("Source", button(failed, "Show source").label.getText())
            assertEquals("Details", button(failed, "Show math error details").label.getText())
            assertNull(visibleBitmap(failed))
            image = all(row).filterIsInstance<ImageView>().single()
            source = button(row, "Show source")
            bitmap = requireNotNull(visibleBitmap(row))
            assertCompact(rtl = false)
            assertTrue(source.requestFocusFromTouch())
            row.layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        fixture.await("settled RTL row") { !row.isLayoutRequested && bounds(source).right <= bounds(image).left }
        fixture.onMain {
            assertCompact(rtl = true)
            assertSame(bitmap, visibleBitmap(row))
            assertSame(source, button(row, "Show source"))
            assertTrue(source.isFocused)
            row.layoutDirection = View.LAYOUT_DIRECTION_LTR
        }
        fixture.await("settled LTR row") { !row.isLayoutRequested && bounds(image).right <= bounds(source).left }
        val pixels = fixture.imagePixels(row)
        assertTrue("The complete fraction still contains visible marks", pixels.any { it != Color.WHITE })
        fixture.onMain { tap(fixture.view, source) }
        fixture.await("canonical fraction source") { visibleText(row).any { it.text.toString() == flow.diagrams().first().source } }
        fixture.onMain {
            assertSame(source, button(row, "Show math"))
            assertNull(visibleBitmap(row))
            assertTrue(button(row, "Show math").performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
        }
        fixture.awaitImage()
        assertArrayEquals(pixels, fixture.imagePixels(row))

        fixture.onMain {
            row.layoutParams = row.layoutParams.apply {
                // There is room for either view on its own, but no room to put them side by side.
                width = maxOf(image.width, source.width) + row.context.readerDp(32)
            }
        }
        fixture.await("stacked math at narrow width") {
            !row.isLayoutRequested && visibleBitmap(row) != null && bounds(source).bottom <= bounds(image).top
        }
        fixture.onMain {
            assertTrue(fullyVisible(image))
            assertTrue(fullyVisible(source))
            assertSame(source, button(row, "Show source"))
            assertEquals(View.NO_ID, image.accessibilityTraversalBefore)
        }
        assertArrayEquals("Reflow must preserve the full fraction at its existing size", pixels, fixture.imagePixels(row))
    }

    @Test fun mermaidImageAndSourceRoundTripWithAccessibleControls() = readerCase("mermaidImageAndSourceRoundTripWithAccessibleControls") { fixture ->
        val flow = markdown("mermaid", mermaid())
        fixture.bind(1, flow)
        fixture.awaitImage()
        fixture.assertColors(redBlue = true)
        val originalPixels = fixture.imagePixels()
        lateinit var originalRow: NativeMarkdownDiagramRow
        lateinit var originalBitmap: Bitmap
        val fullInvalidations = AtomicInteger()
        val detachedRows = AtomicInteger()
        val observer = object : RecyclerView.AdapterDataObserver() {
            override fun onChanged() { fullInvalidations.incrementAndGet() }
        }
        val attachments = object : RecyclerView.OnChildAttachStateChangeListener {
            override fun onChildViewAttachedToWindow(view: View) = Unit
            override fun onChildViewDetachedFromWindow(view: View) {
                if (view === originalRow) detachedRows.incrementAndGet()
            }
        }
        fixture.capture("mermaid-rendered")
        fixture.assertDiagramHeader()
        fixture.onMain {
            originalRow = all(fixture.view).filterIsInstance<NativeMarkdownDiagramRow>().single()
            originalBitmap = requireNotNull(visibleBitmap(fixture.view))
            fixture.view.adapter!!.registerAdapterDataObserver(observer)
            fixture.view.addOnChildAttachStateChangeListener(attachments)
            val control = button(fixture.view, "Show source")
            assertTrue("Source control must have a 48dp target", control.height >= control.context.readerDp(48))
            assertTrue("Source control must support keyboard focus", control.isFocusable)
            tap(fixture.view, control)
        }
        fixture.await("selectable source") { visibleText(fixture.view).any { it.text.toString().contains("Owned Alpha") } }
        fixture.onMain {
            val source = visibleText(fixture.view).first { it.text.toString().contains("Owned Alpha") }
            val diagram = flow.diagrams().single()
            assertEquals(flow.plainText.substring(diagram.start, diagram.end), source.text.toString())
            assertTrue("Canonical source must expose selection", source.createAccessibilityNodeInfo().actionList.any { it.label == "Start selection here" })
            assertEquals("Source tap must not toggle reader chrome", 0, fixture.chromeTaps.get())
            assertNull("Source view must retire the rendered image", visibleBitmap(fixture.view))
            assertTrue("Source view releases its raster allocation", originalBitmap.isRecycled)
            assertSame("A short source projection retains the diagram row", originalRow,
                all(fixture.view).filterIsInstance<NativeMarkdownDiagramRow>().single())
        }
        fixture.capture("mermaid-source")
        fixture.assertSourceGeometry()
        fixture.onMain {
            val row = all(fixture.view).filterIsInstance<NativeMarkdownDiagramRow>().single()
            val source = row.sourceScroll.getChildAt(0)
            assertTrue("Wide source stays in its horizontal scroller", source.width > row.sourceScroll.width)
            row.sourceScroll.scrollTo(source.width - row.sourceScroll.width, 0)
            assertTrue("The source can be panned to its remaining text", row.sourceScroll.scrollX > 0)
        }
        fixture.capture("mermaid-source-panned")
        fixture.assertSourceGeometry()
        fixture.onMain {
            all(fixture.view).filterIsInstance<NativeMarkdownDiagramRow>().single().sourceScroll.scrollTo(0, 0)
            val control = button(fixture.view, "Show diagram")
            assertTrue(control.requestFocusFromTouch())
            assertTrue(fixture.view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER)))
            assertTrue(fixture.view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER)))
        }
        fixture.awaitImage()
        fixture.assertColors(redBlue = true)
        assertArrayEquals("Returning from source preserves every diagram pixel", originalPixels, fixture.imagePixels())
        fixture.assertDiagramHeader()
        fixture.onMain {
            assertEquals(0, fixture.chromeTaps.get())
            assertSame("Returning to the same short diagram retains its row", originalRow,
                all(fixture.view).filterIsInstance<NativeMarkdownDiagramRow>().single())
            assertEquals("A projection-only toggle must not invalidate unrelated rows", 0, fullInvalidations.get())
            assertEquals("A projection-only toggle must not detach the diagram", 0, detachedRows.get())
            assertFalse("Hidden source cannot retain input focus", originalRow.sourceScroll.hasFocus())
            fixture.view.adapter!!.unregisterAdapterDataObserver(observer)
            fixture.view.removeOnChildAttachStateChangeListener(attachments)
        }
    }

    @Test fun mermaidQaDescriptionKeepsImageAndSupportsKeyboardWithoutSource() = readerCase("mermaidQaDescriptionKeepsImageAndSupportsKeyboardWithoutSource") { fixture ->
        val node = JSONObject().put("id", "A").put("label", "Draft").put("kind", "node")
        val envelope = JSONObject().put("semanticGraph", JSONObject()
            .put("version", 1).put("status", "available")
            .put("nodes", JSONArray().put(node)).put("edges", JSONArray())
            .put("title", JSONObject.NULL).put("description", JSONObject.NULL))
        assertEquals("Missing required parent ownership must not silently mean no group",
            DiagramTextDescription.Unavailable("invalid_graph"), readDiagramTextDescription(envelope))
        node.put("parentId", JSONObject.NULL)
        assertTrue("An explicit null parent is a valid ungrouped node",
            readDiagramTextDescription(envelope) is DiagramTextDescription.Available)
        val flow = markdown("mermaid", "flowchart LR\n    A[Draft] --> B[Preview]")
        fixture.bind(81, flow)
        fixture.awaitImage()
        lateinit var row: NativeMarkdownDiagramRow
        lateinit var image: Bitmap
        lateinit var control: NativeMaterialButtonView
        fixture.onMain {
            row = all(fixture.view).filterIsInstance<NativeMarkdownDiagramRow>().single()
            image = requireNotNull(visibleBitmap(row))
            control = button(row, "Show diagram description")
            assertTrue(control is NativeMaterialButtonView)
            assertTrue(control.height >= control.context.readerDp(48))
            assertEquals("Collapsed", ViewCompat.getStateDescription(control).toString())
            assertTrue(control.requestFocusFromTouch())
            assertTrue(fixture.view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER)))
            assertTrue(fixture.view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER)))
        }
        fixture.await("keyboard-expanded semantic description") {
            visibleText(row).any { it.text.toString().startsWith("Diagram text and connections\n") }
        }
        fixture.onMain {
            val description = visibleText(row).single { it.text.toString().startsWith("Diagram text and connections\n") }
            val text = description.text.toString()
            assertTrue(description is NativeText)
            assertTrue(text.lineSequence().any { it == "- Draft" })
            assertTrue(text.lineSequence().any { it == "- Preview" })
            assertTrue("The real render describes the authored direction", text.contains("Draft points to Preview."))
            assertTrue(description.isTextSelectable)
            assertEquals(text, description.createAccessibilityNodeInfo().text.toString())
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_YES, description.importantForAccessibility)
            assertEquals(View.ACCESSIBILITY_LIVE_REGION_NONE, description.accessibilityLiveRegion)
            assertEquals("Expanded", ViewCompat.getStateDescription(control).toString())
            assertSame("Description disclosure retains the current image", image, visibleBitmap(row))
            assertEquals("Description does not require canonical source mode", View.GONE, row.sourceScroll.visibility)
            assertTrue(all(row).filterIsInstance<ImageView>().single().contentDescription.toString().contains("Show description"))
            row.bind(81, flow.diagrams().single(), false, false, 1f, Color.BLACK, Color.WHITE, true,
                ThemeSettings(ReadingMode.ORIGINAL), {}, {})
            assertSame("A no-op bind must not replace pixels", image, visibleBitmap(row))
            assertSame(control, button(row, "Hide diagram description"))
            assertEquals(text, visibleText(row).single { it === description }.text.toString())
            assertTrue("Selectable description can take keyboard focus", description.requestFocusFromTouch())
            assertTrue(control.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            assertFalse("Collapse retires selectable text focus", description.isFocused)
            assertEquals(View.GONE, description.visibility)
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, description.importantForAccessibility)
            assertSame(image, visibleBitmap(row))
            assertEquals(0, fixture.chromeTaps.get())
        }
        fixture.capture("mermaid-qa-description-collapsed")
    }

    @Test fun diagramDescriptionRetiresAcrossSourceInactiveOwnerAndError() = readerCase("diagramDescriptionRetiresAcrossSourceInactiveOwnerAndError") { fixture ->
        val value = markdown("mermaid", "flowchart LR\n A[First] --> B[Second]").diagrams().single()
        val semanticText = "Owned complete description: First points to Second."
        val graphic = DiagramGraphic("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"16\" height=\"16\"><rect width=\"16\" height=\"16\" fill=\"#ff0000\"/></svg>",
            16f, 16f, DiagramTextDescription.Available(semanticText))
        lateinit var row: NativeMarkdownDiagramRow
        val ready = AtomicInteger()
        fixture.onMain { activity ->
            fixture.root.removeView(fixture.view)
            row = NativeMarkdownDiagramRow(activity, fixture.scope, HorizontalScrollView(activity).apply { addView(TextView(activity)) }) { _, _, _, signal ->
                signal.throwIfCanceled()
                graphic
            }
            fixture.root.addView(row, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        fun bind(key: Long = 82, sourceVisible: Boolean = false) {
            row.bind(key, value, sourceVisible, false, 1f, Color.BLACK, Color.WHITE, true,
                ThemeSettings(ReadingMode.ORIGINAL), {}, { ready.incrementAndGet() })
        }
        fun description() = all(row).filterIsInstance<TextView>().single { it.text.toString() == semanticText }
        try {
            fixture.await("attached description row") { row.width > 0 && row.isAttachedToWindow }
            fixture.onMain { bind() }
            fixture.await("description projection") { ready.get() == 1 && visibleBitmap(row) != null }
            for (boundary in listOf("source", "inactive")) {
                val previousReady = ready.get()
                var down = 0L
                lateinit var control: NativeMaterialButtonView
                lateinit var text: TextView
                fixture.onMain {
                    control = button(row, "Show diagram description")
                    assertTrue(control.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                    text = description()
                    assertTrue(text.requestFocusFromTouch())
                    assertTrue(control.requestFocusFromTouch())
                    down = SystemClock.uptimeMillis()
                    assertTrue(row.dispatchKeyEvent(KeyEvent(down, down, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 0)))
                    if (boundary == "source") bind(sourceVisible = true) else row.setActive(false)
                    assertFalse("$boundary retires held input", control.isPressed)
                    assertFalse("$boundary hides obsolete description", text.isShown)
                    assertFalse(text.isFocused)
                    assertNull(visibleBitmap(row))
                    if (boundary == "source") bind() else row.setActive(true)
                }
                fixture.await("$boundary returns current description") { ready.get() == previousReady + 1 && visibleBitmap(row) != null }
                fixture.onMain {
                    assertSame(control, button(row, "Show diagram description"))
                    assertTrue(control.requestFocusFromTouch())
                    row.dispatchKeyEvent(KeyEvent(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER, 0))
                    assertEquals("Old key release cannot expand newly admitted text", "Show diagram description", control.contentDescription.toString())
                    assertFalse(description().isShown)
                }
            }
            fixture.onMain {
                assertTrue(button(row, "Show diagram description").performClick())
                val oldText = description()
                bind(key = 83)
                assertFalse("A new owner immediately hides old semantics", oldText.isShown)
                assertFalse(all(row).filterIsInstance<TextView>().any { it.text.toString() == semanticText })
            }
            fixture.await("new owner's image and description") { ready.get() == 4 && visibleBitmap(row) != null }
            fixture.onMain {
                val control = button(row, "Show diagram description")
                assertTrue(control.performClick())
                row.bind(83, markdown("mermaid", "").diagrams().single(), false, false, 1f,
                    Color.BLACK, Color.WHITE, true, ThemeSettings(ReadingMode.ORIGINAL), {}, {})
                assertNull(visibleBitmap(row))
                assertFalse(all(row).filterIsInstance<TextView>().any { it.text.toString() == semanticText })
                assertSame("Error reuses the shared disclosure control", control, button(row, "Show diagram error details"))
                assertEquals("Show diagram error details", control.contentDescription.toString())
                assertTrue(control.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            }
            fixture.await("error disclosure replaces semantic text") {
                visibleText(row).any { it.text.toString() == "The diagram source is empty." }
            }
            fixture.onMain {
                val control = button(row, "Hide diagram error details")
                row.release()
                assertFalse(control.isShown)
                assertFalse(visibleText(row).any { it.text.toString() == semanticText })
            }
        } finally { fixture.cleanup { row.release(); fixture.root.removeView(row) } }
    }

    @Test fun groupedMermaidRendererDescribesMembershipAndLabelledArrow() = readerCase("groupedMermaidRendererDescribesMembershipAndLabelledArrow") { fixture ->
        val source = """
            flowchart LR
                subgraph G[Planning]
                    A[Draft]
                    B[Preview]
                end
                A -->|review| B
        """.trimIndent()
        fixture.bind(84, markdown("mermaid", source))
        fixture.awaitImage()
        lateinit var image: Bitmap
        fixture.onMain {
            image = requireNotNull(visibleBitmap(fixture.view))
            assertTrue(button(fixture.view, "Show diagram description").performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
        }
        fixture.await("real grouped Mermaid semantic disclosure") {
            visibleText(fixture.view).any { it.text.toString().startsWith("Diagram text and connections\n") }
        }
        fixture.onMain {
            val row = all(fixture.view).filterIsInstance<NativeMarkdownDiagramRow>().single()
            val description = visibleText(row).single { it.text.toString().startsWith("Diagram text and connections\n") }
            val text = description.text.toString()
            assertTrue(text.lineSequence().any { it == "- Planning (group)" })
            assertTrue(text.lineSequence().any { it == "- Draft, in Planning" })
            assertTrue(text.lineSequence().any { it == "- Preview, in Planning" })
            assertTrue(text.contains("Draft points to Preview (review)."))
            assertTrue(description.isTextSelectable)
            assertEquals(text, description.createAccessibilityNodeInfo().text.toString())
            assertSame("Group description belongs to the displayed real-renderer image", image, visibleBitmap(row))
            assertEquals(View.GONE, row.sourceScroll.visibility)
            assertNotNull(button(row, "Show source"))
        }
        fixture.capture("mermaid-grouped-description")
    }

    @Test fun sequenceRendererKeepsImageWithExplicitUnavailableDescriptionAndSource() = readerCase("sequenceRendererKeepsImageWithExplicitUnavailableDescriptionAndSource") { fixture ->
        val source = """
            sequenceDiagram
                participant Draft
                participant Preview
                Draft->>Preview: review
        """.trimIndent()
        val flow = markdown("mermaid", source)
        fixture.bind(85, flow)
        fixture.awaitImage()
        val unavailable = "Mermaid diagram. This diagram type does not yet have a text description. Show source to read its text."
        fixture.onMain {
            val row = all(fixture.view).filterIsInstance<NativeMarkdownDiagramRow>().single()
            val bitmap = requireNotNull(visibleBitmap(row))
            val image = all(row).filterIsInstance<ImageView>().single()
            assertEquals(unavailable, image.contentDescription.toString())
            assertEquals(unavailable, image.createAccessibilityNodeInfo().contentDescription.toString())
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_YES, image.importantForAccessibility)
            assertFalse("Unavailable semantics must not expose an empty disclosure action", all(row).filterIsInstance<NativeMaterialButtonView>().any {
                it.isShown && it.contentDescription.toString() in setOf("Show diagram description", "Hide diagram description")
            })
            assertFalse(visibleText(row).any { it.text.toString().startsWith("Diagram text and connections\n") })
            assertFalse(all(row).filterIsInstance<NativeMaterialButtonView>().any { it.isShown && it.label.getText() == "Retry diagram" })
            assertSame("Unavailable semantics must retain the successfully rendered image", bitmap, visibleBitmap(row))
            assertEquals(View.GONE, row.sourceScroll.visibility)
            assertNotNull(button(row, "Show source"))
        }
        fixture.capture("sequence-description-unavailable")
        fixture.onMain { assertTrue(button(fixture.view, "Show source").performClick()) }
        fixture.await("selectable canonical sequence source") {
            visibleText(fixture.view).any { it.text.toString() == flow.diagrams().single().source }
        }
        fixture.onMain {
            val row = all(fixture.view).filterIsInstance<NativeMarkdownDiagramRow>().single()
            assertNull("Only the explicit source action retires the image", visibleBitmap(row))
            assertEquals(View.VISIBLE, row.sourceScroll.visibility)
            assertNotNull(button(row, "Show diagram"))
            assertFalse(all(row).filterIsInstance<NativeMaterialButtonView>().any {
                it.isShown && it.contentDescription.toString() in setOf("Show diagram description", "Hide diagram description")
            })
        }
    }

    @Test fun unchangedEmptySearchRetainsThePublishedDiagramRow() = readerCase("unchangedEmptySearchRetainsThePublishedDiagramRow") { fixture ->
        val publishedChanges = AtomicInteger()
        val detachedRows = AtomicInteger()
        val observer = object : RecyclerView.AdapterDataObserver() {
            override fun onChanged() {
                if (fixture.view.adapter!!.itemCount > 0) publishedChanges.incrementAndGet()
            }
        }
        val attachments = object : RecyclerView.OnChildAttachStateChangeListener {
            override fun onChildViewAttachedToWindow(view: View) = Unit
            override fun onChildViewDetachedFromWindow(view: View) {
                if (view is NativeMarkdownDiagramRow) detachedRows.incrementAndGet()
            }
        }
        fixture.onMain { fixture.view.adapter!!.registerAdapterDataObserver(observer) }
        try {
            fixture.bind(84, markdown("mermaid", mermaid()))
            fixture.awaitImage()
            fixture.await("initial empty search result") { fixture.results == Triple(84L, 0, 0) }
            lateinit var row: NativeMarkdownDiagramRow
            lateinit var bitmap: Bitmap
            var previousResults = 0
            fixture.onMain {
                assertEquals("Initial empty search must publish the diagram projection only once", 1, publishedChanges.get())
                row = all(fixture.view).filterIsInstance<NativeMarkdownDiagramRow>().single()
                bitmap = requireNotNull(visibleBitmap(fixture.view))
                fixture.view.addOnChildAttachStateChangeListener(attachments)
                previousResults = fixture.searchResultCount
                fixture.view.search("")
            }
            fixture.await("repeated empty search result") { fixture.searchResultCount > previousResults }
            fixture.onMain {
                assertEquals(Triple(84L, 0, 0), fixture.results)
                assertEquals("An unchanged empty query must not invalidate the row projection", 1, publishedChanges.get())
                assertSame(row, all(fixture.view).filterIsInstance<NativeMarkdownDiagramRow>().single())
                assertSame("The existing rendered bitmap must stay owned by the retained row", bitmap, visibleBitmap(fixture.view))
                assertFalse(bitmap.isRecycled)
                assertEquals("An unchanged empty query must not detach the diagram row", 0, detachedRows.get())
            }
        } finally { fixture.cleanup {
            fixture.view.adapter!!.unregisterAdapterDataObserver(observer)
            fixture.view.removeOnChildAttachStateChangeListener(attachments)
        } }
    }

    @Test fun clearingPendingSearchCannotPublishAStaleDiagramMatch() = readerCase("clearingPendingSearchCannotPublishAStaleDiagramMatch") { fixture ->
        val marker = "OWNED_PENDING_DIAGRAM_SEARCH"
        fixture.bind(85, markdown("mermaid", mermaid() + "\n%% $marker"))
        fixture.awaitImage()
        lateinit var pendingSearch: Job
        var previousResults = 0
        fixture.onMain {
            previousResults = fixture.searchResultCount
            val previousJobs = fixture.scope.coroutineContext[Job]!!.children.toSet()
            fixture.view.search(marker)
            pendingSearch = fixture.scope.coroutineContext[Job]!!.children.single { it !in previousJobs }
            assertTrue("The nonempty query must be pending before it is cleared", pendingSearch.isActive)
            // Both calls run before Main can accept the worker's search result.
            fixture.view.search("")
            assertTrue("Clearing must cancel the pending nonempty query", pendingSearch.isCancelled)
        }
        fixture.await("cancelled query and empty replacement result") {
            pendingSearch.isCompleted && fixture.searchResultCount == previousResults + 1 &&
                fixture.results == Triple(85L, 0, 0)
        }
        fixture.awaitImage()
        fixture.onMain {
            assertEquals("Clearing retains the single diagram projection", 1, fixture.view.adapter!!.itemCount)
            assertTrue(all(fixture.view).filterIsInstance<NativeMarkdownDiagramRow>().single().showsImage)
            assertFalse(visibleText(fixture.view).any { text ->
                (text.text as? Spanned)?.let { it.getSpans(0, it.length, BackgroundColorSpan::class.java).isNotEmpty() } == true
            })
        }
    }

    @Test fun repeatedEmptySearchFinishesAnInactiveHighlightClear() = readerCase("repeatedEmptySearchFinishesAnInactiveHighlightClear") { fixture ->
        val marker = "OWNED_HIGHLIGHT_TO_CLEAR"
        val document = MarkdownDocument.parse("Owned plain text $marker stays readable.")
        val state = NativeReaderTextState(86, document.plainText, document, false, TextPosition(),
            Color.BLACK, Color.WHITE, "", true, ThemeSettings(ReadingMode.ORIGINAL))
        fun highlighted() = visibleText(fixture.view).any { text ->
            (text.text as? Spanned)?.let { it.getSpans(0, it.length, BackgroundColorSpan::class.java).isNotEmpty() } == true
        }
        fixture.onMain { fixture.view.bind(state) }
        fixture.await("initial plain text") { fixture.results == Triple(86L, 0, 0) &&
            visibleText(fixture.view).any { it.text.toString().contains(marker) } }
        fixture.onMain { fixture.view.search(marker) }
        fixture.await("visible ordinary-text match") { fixture.results == Triple(86L, 1, 1) && highlighted() }
        lateinit var pendingClear: Job
        var previousResults = 0
        fixture.onMain {
            fixture.view.bind(state.copy(active = false))
            assertTrue("Inactive binding retains the old rendered highlights until its pending clear", highlighted())
            previousResults = fixture.searchResultCount
            val previousJobs = fixture.scope.coroutineContext[Job]!!.children.toSet()
            fixture.view.bind(state)
            pendingClear = fixture.scope.coroutineContext[Job]!!.children.single { it !in previousJobs }
            assertTrue("Reactivation must start the required highlight clear", pendingClear.isActive)
            fixture.view.search("")
            assertTrue("The repeated empty query supersedes the pending clearing job", pendingClear.isCancelled)
        }
        fixture.await("completed replacement clear without stale highlights") {
            pendingClear.isCompleted && fixture.searchResultCount == previousResults + 1 &&
                fixture.results == Triple(86L, 0, 0) && !highlighted() &&
                visibleText(fixture.view).any { it.text.toString().contains(marker) }
        }
    }

    @Test fun searchExpandsCanonicalDiagramChunksAndClearingRestoresImage() = readerCase("searchExpandsCanonicalDiagramChunksAndClearingRestoresImage") { fixture ->
        val marker = "OWNED_DIAGRAM_SEARCH_TARGET"
        val source = mermaid() + "\n" + (0 until 240).joinToString("\n") { "%% Owned comment $it for bounded source chunks" } + "\n%% $marker"
        val flow = markdown("mermaid", source)
        fixture.bind(2, flow)
        fixture.awaitImage()
        fixture.onMain { assertEquals("The complete fenced diagram should occupy one row", 1, fixture.view.adapter!!.itemCount) }
        fixture.onMain { fixture.view.search(marker) }
        fixture.await("highlighted source match") {
            fixture.results == Triple(2L, 1, 1) && visibleText(fixture.view).any { text ->
                val value = text.text
                value is Spanned && markerVisible(text, marker) && value.getSpans(0, value.length, BackgroundColorSpan::class.java).any { span ->
                    val start = value.getSpanStart(span); val end = value.getSpanEnd(span)
                    start >= 0 && end > start && value.subSequence(start, end).toString() == marker
                }
            }
        }
        fixture.onMain {
            assertEquals(flow.plainText.indexOf(marker), fixture.view.selectedSearchOffset())
            assertTrue("Search must retain bounded source rows", fixture.view.adapter!!.itemCount > 2)
            assertNull(visibleBitmap(fixture.view))
        }
        fixture.capture("mermaid-search")
        fixture.onMain { fixture.view.search("") }
        fixture.awaitImage()
        fixture.onMain {
            assertEquals(1, fixture.view.adapter!!.itemCount)
            assertEquals(Triple(2L, 0, 0), fixture.results)
        }
        fixture.assertColors(redBlue = true)
    }

    @Test fun graphvizFenceRendersAuthoredNodesAndExposesExactSource() = readerCase("graphvizFenceRendersAuthoredNodesAndExposesExactSource") { fixture ->
        val flow = markdown("dot", "digraph Owned { rankdir=LR; node [style=filled]; a [label=\"Owned Alpha\", fillcolor=\"#ff0000\"]; b [label=\"Owned Beta\", fillcolor=\"#0066ff\"]; a -> b; }   ")
        fixture.bind(3, flow)
        fixture.awaitImage()
        fixture.assertColors(redBlue = true)
        fixture.capture("graphviz-rendered")
        fixture.assertDiagramHeader()
        fixture.onMain { assertTrue(button(fixture.view, "Show source").performClick()) }
        fixture.await("Graphviz source") { visibleText(fixture.view).any { it.text.toString().contains("digraph Owned") } }
        fixture.onMain {
            val diagram = flow.diagrams().single()
            assertEquals(flow.plainText.substring(diagram.start, diagram.end),
                visibleText(fixture.view).first { it.text.toString().contains("digraph Owned") }.text.toString())
        }
    }

    @Test fun invalidDiagramOffersRetryAndValidReplacementRenders() = readerCase("invalidDiagramOffersRetryAndValidReplacementRenders") { fixture ->
        // Graphviz's public failure status cannot distinguish parser from renderer faults.
        // Keep the retry action for this deliberately ambiguous failure category.
        fixture.bind(4, markdown("dot", "digraph Owned { a -> }"))
        fixture.awaitError()
        fixture.capture("invalid-error")
        fixture.assertErrorGeometry(retryExpected = true)
        lateinit var diagnostic: String
        fixture.onMain {
            diagnostic = failureMessage(all(fixture.view).filterIsInstance<NativeMarkdownDiagramRow>().single())
            assertTrue(button(fixture.view, "Show diagram error details").performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
        }
        fixture.assertDetails(diagnostic, expanded = true)
        fixture.capture("invalid-details")
        fixture.onMain {
            assertNotNull(button(fixture.view, "Show source"))
            assertNull(visibleBitmap(fixture.view))
            assertTrue(button(fixture.view, "Retry diagram").performClick())
            assertTrue("Retry must start a fresh visible attempt", visibleText(fixture.view).any { it.text.toString() == "Rendering diagram…" })
            assertFalse("A retry hides the old diagnostic", visibleText(fixture.view).any { it.text.toString() == diagnostic })
            assertFalse(all(fixture.view).filterIsInstance<NativeMaterialButtonView>().any { it.isShown && it.contentDescription.toString() in setOf("Show diagram error details", "Hide diagram error details") })
        }
        fixture.awaitError()
        fixture.assertErrorGeometry(retryExpected = true)
        fixture.onMain { assertNotNull("A new failure starts collapsed", button(fixture.view, "Show diagram error details")) }
        fixture.bind(5, markdown("mermaid", mermaid()))
        fixture.awaitImage()
        fixture.assertColors(redBlue = true)
        fixture.onMain {
            assertFalse(visibleText(fixture.view).any { it.text.toString().startsWith("Diagram could not be rendered.") })
            assertFalse(all(fixture.view).filterIsInstance<NativeMaterialButtonView>().any { it.isShown && it.label.getText() == "Retry diagram" })
            assertFalse("Success hides the failure disclosure", all(fixture.view).filterIsInstance<NativeMaterialButtonView>().any {
                it.isShown && it.contentDescription.toString() in setOf("Show diagram error details", "Hide diagram error details")
            })
        }
        fixture.capture("error-recovered")
        fixture.assertDiagramHeader()

        // Exercise allocation failure without exhausting the device: the next attempt uses
        // the real offline engine and raster path, with the same canonical source.
        lateinit var row: NativeMarkdownDiagramRow
        lateinit var failedJob: Job
        val attempts = AtomicInteger()
        val ready = AtomicInteger()
        val diagram = markdown("mermaid", mermaid()).diagrams().single()
        val jobField = NativeMarkdownDiagramRow::class.java.getDeclaredField("job").apply { isAccessible = true }
        fixture.onMain { activity ->
            fixture.root.removeView(fixture.view)
            val source = HorizontalScrollView(activity).apply {
                addView(TextView(activity).apply { text = diagram.source; setTextIsSelectable(true) })
            }
            row = NativeMarkdownDiagramRow(activity, fixture.scope, source) { context, text, engine, signal ->
                check(Looper.myLooper() != Looper.getMainLooper()) { "Diagram allocation must stay off Main" }
                if (attempts.incrementAndGet() == 1) throw OutOfMemoryError("Owned diagram allocation failure")
                DiagramRenderer.render(context, text, engine, signal)
            }
            fixture.root.addView(row, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        fun bind(sourceVisible: Boolean) {
            row.bind(6, diagram, sourceVisible, false, 1f, Color.BLACK, Color.WHITE, true,
                ThemeSettings(ReadingMode.ORIGINAL), { bind(!sourceVisible) }, { ready.incrementAndGet() })
        }
        try {
            fixture.await("attached allocation-recovery row") { row.width > 0 && row.isAttachedToWindow }
            fixture.onMain { bind(false); failedJob = jobField.get(row) as Job }
            fixture.await("local diagram allocation failure") {
                failedJob.isCompleted && ready.get() == 1 && visibleText(row).any { it.text.toString() == "Diagram could not be rendered." }
            }
            fixture.onMain {
                assertFalse("A handled worker allocation failure must not cancel its job", failedJob.isCancelled)
                assertTrue("The reader scope must remain active", fixture.scope.coroutineContext[Job]?.isActive == true)
                assertEquals(1, attempts.get())
                assertNull(visibleBitmap(row))
                assertEquals("There wasn't enough memory to render this diagram. Retry or show the source.", failureMessage(row))
                assertTrue(button(row, "Show diagram error details").performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            }
            fixture.await("expanded memory diagnostic") { visibleText(row).any { it.text.toString() == failureMessage(row) } }
            fixture.onMain {
                assertTrue(button(row, "Retry diagram").isEnabled)
                assertTrue(button(row, "Show source").performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            }
            fixture.await("canonical source after allocation failure") { visibleText(row).any { it.text.toString() == diagram.source } }
            fixture.onMain {
                assertEquals("Opening the source must not retry a failed render", 1, attempts.get())
                assertTrue(button(row, "Show diagram").performClick())
                assertTrue(button(row, "Retry diagram").performClick())
            }
            fixture.await("real diagram after allocation recovery") { attempts.get() == 2 && visibleBitmap(row) != null && jobField.get(row) == null }
            fixture.onMain {
                assertTrue(fixture.scope.coroutineContext[Job]?.isActive == true)
                assertEquals(diagram.source, (row.sourceScroll.getChildAt(0) as TextView).text.toString())
                assertFalse(visibleText(row).any { it.text.toString() == "Diagram could not be rendered." })
                assertFalse(all(row).filterIsInstance<NativeMaterialButtonView>().any { it.isShown && (it.label.getText() == "Retry diagram" || it.contentDescription.toString() in setOf("Show diagram error details", "Hide diagram error details")) })
            }
            fixture.capture("allocation-recovered", row)
            val originalPixels = fixture.imagePixels(row)
            fixture.onMain { row.updateAppearance(ThemeSettings(ReadingMode.INVERT)) }
            fixture.await("rethemed completed graphic") { ready.get() == 3 && visibleBitmap(row) != null && jobField.get(row) == null }
            fixture.onMain { assertEquals("Appearance reuses successful layout", 2, attempts.get()) }
            assertArrayEquals(IntArray(originalPixels.size) { originalPixels[it] xor 0x00ffffff }, fixture.imagePixels(row))
            var targetWidth = 0
            var resizedDisplayWidth = 0
            fixture.onMain {
                targetWidth = row.width - row.context.readerDp(40)
                assertTrue(targetWidth > row.context.readerDp(32))
                row.layoutParams = row.layoutParams.apply { width = targetWidth }
            }
            fixture.await("resized projection of completed graphic") {
                row.width == targetWidth && ready.get() == 4 && visibleBitmap(row) != null && jobField.get(row) == null
            }
            fixture.onMain {
                assertEquals("Width changes reuse successful layout", 2, attempts.get())
                resizedDisplayWidth = all(row).filterIsInstance<ImageView>().single().measuredWidth
                assertTrue("The completed graphic fits the resized viewport at normal zoom",
                    resizedDisplayWidth in 1..(targetWidth - row.context.readerDp(32)))
            }
            fixture.onMain {
                row.bind(6, diagram, false, false, 1.5f, Color.WHITE, Color.BLACK, true,
                    ThemeSettings(ReadingMode.INVERT), {}, { ready.incrementAndGet() })
            }
            fixture.await("zoomed projection of completed graphic") { ready.get() == 5 && visibleBitmap(row) != null && jobField.get(row) == null }
            fixture.onMain {
                assertEquals("Zoom reuses successful layout", 2, attempts.get())
                assertTrue("Zoom scales the same completed display width, allowing one pixel of rounding",
                    kotlin.math.abs(all(row).filterIsInstance<ImageView>().single().measuredWidth -
                        (resizedDisplayWidth * 1.5f).toInt()) <= 1)
            }
            lateinit var obsoleteProjection: Job
            fixture.onMain {
                row.updateAppearance(ThemeSettings(ReadingMode.ORIGINAL))
                obsoleteProjection = jobField.get(row) as Job
                row.updateAppearance(ThemeSettings(ReadingMode.INVERT))
            }
            fixture.await("latest cached projection replaces queued pixels") {
                obsoleteProjection.isCompleted && ready.get() == 6 && visibleBitmap(row) != null && jobField.get(row) == null
            }
            fixture.onMain {
                assertEquals("Queued projection replacement does not rerun layout", 2, attempts.get())
                assertEquals(Color.BLACK, requireNotNull(visibleBitmap(row)).getPixel(0, 0))
                row.bind(7, diagram, false, false, 1f, Color.BLACK, Color.WHITE, true,
                    ThemeSettings(ReadingMode.ORIGINAL), {}, { ready.incrementAndGet() })
            }
            fixture.await("new owner renders its own graphic") { attempts.get() == 3 && ready.get() == 7 && jobField.get(row) == null }
            val replacement = markdown("mermaid", mermaid(alternate = true)).diagrams().single()
            fixture.onMain {
                row.bind(7, replacement, false, false, 1f, Color.BLACK, Color.WHITE, true,
                    ThemeSettings(ReadingMode.ORIGINAL), {}, { ready.incrementAndGet() })
            }
            fixture.await("changed same-owner source renders") { attempts.get() == 4 && ready.get() == 8 && jobField.get(row) == null }
            fixture.assertColors(redBlue = false, target = row)
        } finally { fixture.cleanup { row.release(); fixture.root.removeView(row) } }
    }

    @Test fun retainedGraphicBudgetAndVisibilityBoundariesKeepRenderingRecoverable() = readerCase("retainedGraphicBudgetAndVisibilityBoundariesKeepRenderingRecoverable") { fixture ->
        val prefix = "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"16\" height=\"16\"><!--"
        val suffix = "--><rect width=\"16\" height=\"16\" fill=\"#ff0000\"/></svg>"
        val diagram = markdown("mermaid", mermaid()).diagrams().single()
        val jobField = NativeMarkdownDiagramRow::class.java.getDeclaredField("job").apply { isAccessible = true }
        val graphicField = NativeMarkdownDiagramRow::class.java.getDeclaredField("retainedGraphic").apply { isAccessible = true }
        val description = DiagramTextDescription.Available("Owned retained diagram description.")
        for (characters in listOf(65_536, 65_537)) {
            val svgCharacters = characters - description.text.length
            val graphic = DiagramGraphic(prefix + "x".repeat(svgCharacters - prefix.length - suffix.length) + suffix,
                16f, 16f, description)
            assertTrue("Each SVG alone fits the payload budget", graphic.svgUtf16Bytes < 128L * 1024L)
            assertEquals("The complete description counts toward retained payload", characters.toLong() * 2L, graphic.retainedUtf16Bytes)
            val calls = AtomicInteger()
            val ready = AtomicInteger()
            lateinit var row: NativeMarkdownDiagramRow
            fixture.onMain { activity ->
                fixture.root.removeView(fixture.view)
                row = NativeMarkdownDiagramRow(activity, fixture.scope, HorizontalScrollView(activity).apply { addView(TextView(activity)) }) { _, _, _, signal ->
                    check(Looper.myLooper() != Looper.getMainLooper())
                    signal.throwIfCanceled()
                    calls.incrementAndGet()
                    graphic
                }
                fixture.root.addView(row, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
            }
            fun bind(sourceVisible: Boolean = false, active: Boolean = true) {
                row.bind(50, diagram, sourceVisible, false, 1f, Color.BLACK, Color.WHITE, active,
                    ThemeSettings(ReadingMode.ORIGINAL), {}, { ready.incrementAndGet() })
            }
            try {
                fixture.await("attached bounded SVG row") { row.width > 0 && row.isAttachedToWindow }
                fixture.onMain { bind() }
                fixture.await("bounded SVG rendered") { ready.get() == 1 && visibleBitmap(row) != null && jobField.get(row) == null }
                fixture.onMain { row.updateAppearance(ThemeSettings(ReadingMode.INVERT)) }
                fixture.await("bounded SVG rethemed") { ready.get() == 2 && visibleBitmap(row) != null && jobField.get(row) == null }
                fixture.onMain {
                    assertEquals("Only the at-limit combined SVG and description may be reused", if (characters == 65_536) 1 else 2, calls.get())
                    assertEquals(Color.CYAN, requireNotNull(visibleBitmap(row)).getPixel(0, 0))
                }
                for (boundary in listOf("source", "appearance", "appearance-pause", "appearance-detach", "inactive", "detach", "release")) {
                    val priorCalls = calls.get()
                    val priorReady = ready.get()
                    val expectedCalls = priorCalls + if (boundary in setOf("source", "appearance") && characters == 65_536) 0 else 1
                    if (boundary == "inactive") fixture.await("accepted image viewport settled") { settledHierarchy(row) }
                    var acceptedViewportHeight = 0
                    fixture.onMain {
                        if (boundary == "inactive") {
                            acceptedViewportHeight = (all(row).filterIsInstance<ImageView>().single().parent as View).height
                            assertTrue("The accepted viewport has a real measured height", acceptedViewportHeight > 0)
                        }
                        val retiredBitmap = requireNotNull(visibleBitmap(row))
                        when (boundary) {
                            "source" -> { bind(true); assertNull(visibleBitmap(row)); bind() }
                            "appearance", "appearance-pause", "appearance-detach" -> {
                                row.setActive(false, retainCompletedGraphic = true)
                                assertNull(visibleBitmap(row))
                                assertNull("The modal never keeps a live worker", jobField.get(row))
                                if (characters == 65_536) assertSame(graphic, graphicField.get(row))
                                else assertNull("Over-budget payloads stay unretained", graphicField.get(row))
                                // Adapter rebinds while Appearance is open must obey the same policy.
                                bind(active = false)
                                if (characters == 65_536) assertSame(graphic, graphicField.get(row))
                                else assertNull(graphicField.get(row))
                                when (boundary) {
                                    "appearance-pause" -> {
                                        row.setActive(false)
                                        assertNull("A real pause revokes an already-inactive row", graphicField.get(row))
                                        row.setActive(false, retainCompletedGraphic = true)
                                        assertNull("Regranting modal policy cannot resurrect retired content", graphicField.get(row))
                                    }
                                    "appearance-detach" -> {
                                        fixture.root.removeView(row)
                                        assertNull("Detach revokes even a modal-retained graphic", graphicField.get(row))
                                        fixture.root.addView(row, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
                                    }
                                }
                                assertNull(jobField.get(row))
                                row.setActive(true)
                            }
                            "inactive" -> { row.setActive(false); assertNull(visibleBitmap(row)) }
                            "detach" -> {
                                fixture.root.removeView(row)
                                assertNull(visibleBitmap(row))
                                fixture.root.addView(row, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
                            }
                            else -> { row.release(); assertNull(visibleBitmap(row)); bind() }
                        }
                        assertTrue("$boundary must release its former raster", retiredBitmap.isRecycled)
                    }
                    if (boundary == "inactive") {
                        fixture.await("inactive same-content geometry settled") { settledHierarchy(row) }
                        fixture.onMain {
                            val viewport = all(row).filterIsInstance<ImageView>().single().parent as View
                            assertTrue("Inactive content keeps its accepted image viewport", viewport.isShown)
                            assertEquals("Discarding render resources retains accepted dimensions", acceptedViewportHeight, viewport.height)
                            fixture.root.removeView(row)
                            fixture.root.addView(row, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
                        }
                        fixture.await("inactive reattachment retains accepted geometry") { settledHierarchy(row) }
                        fixture.onMain {
                            val viewport = all(row).filterIsInstance<ImageView>().single().parent as View
                            assertTrue("Reattached content keeps its accepted image viewport", viewport.isShown)
                            assertEquals("Same-content detach retains accepted dimensions", acceptedViewportHeight, viewport.height)
                            row.setActive(true)
                        }
                    }
                    fixture.await("$boundary publishes its correctly owned graphic") {
                        ready.get() == priorReady + 1 && visibleBitmap(row) != null && jobField.get(row) == null
                    }
                    fixture.onMain {
                        assertEquals("Only source or the unchanged owned modal may reuse a bounded graphic", expectedCalls, calls.get())
                    }
                }
            } finally { fixture.cleanup { row.release(); fixture.root.removeView(row) } }
        }
    }

    @Test fun appearanceCoverKeepsReadyMathVisibleWithoutInputOrStaleTheme() = readerCase("appearance-math-presentation") { fixture ->
        val flow = markdown("math", "\\frac{1}{2}")
        val original = ThemeSettings(ReadingMode.ORIGINAL)
        val active = NativeReaderTextState(97, flow.plainText, flow, false, TextPosition(), Color.BLACK, Color.WHITE,
            "", true, original)
        val covered = active.copy(active = false, retainInactiveDiagrams = true)
        fixture.onMain { fixture.view.bind(active) }
        fixture.awaitImage()
        fixture.await("completed, visible fraction") { settledHierarchy(fixture.view) }
        fixture.onMain {
            val row = all(fixture.view).filterIsInstance<NativeMarkdownDiagramRow>().single()
            val bitmap = requireNotNull(visibleBitmap(row))
            val source = all(row).filterIsInstance<NativeMaterialButtonView>().first { it.isShown }
            assertTrue(source.isEnabled)
            fixture.view.bind(covered)
            assertSame("Opening Appearance preserves completed pixels behind it", bitmap, visibleBitmap(row))
            assertFalse(bitmap.isRecycled)
            assertFalse("The covered row cannot interact", source.isEnabled)
            fixture.view.bind(active)
            assertSame("Dismissal hands retained pixels straight back to the reader", bitmap, visibleBitmap(row))
            assertTrue(source.isEnabled)
        }
        fixture.await("resumed fraction settled") { settledHierarchy(fixture.view) }
        fixture.onMain {
            val row = all(fixture.view).filterIsInstance<NativeMarkdownDiagramRow>().single()
            val bitmap = requireNotNull(visibleBitmap(row))
            fixture.view.bind(covered)
            assertSame(bitmap, visibleBitmap(row))
            val changed = ThemeSettings(ReadingMode.INVERT)
            val palette = DocumentColors.palette(changed)
            fixture.view.bind(covered.copy(settings = changed, foreground = palette.foreground, background = palette.background))
            assertTrue("Changing the appearance retires the old raster", bitmap.isRecycled)
            assertNull(visibleBitmap(row))
        }
    }

    @Test fun pausedCompletedPixelsRetireAtOwnedContentAndGeometryBoundaries() = readerCase("paused-presentation-boundaries") { fixture ->
        val original = markdown("mermaid", mermaid()).diagrams().single()
        val replacement = markdown("mermaid", mermaid(alternate = true)).diagrams().single()
        val ready = AtomicInteger()
        val calls = AtomicInteger()
        lateinit var row: NativeMarkdownDiagramRow
        fixture.onMain { activity ->
            fixture.root.removeView(fixture.view)
            row = NativeMarkdownDiagramRow(activity, fixture.scope, HorizontalScrollView(activity).apply { addView(TextView(activity)) }) { _, _, _, signal ->
                signal.throwIfCanceled()
                calls.incrementAndGet()
                DiagramGraphic("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"16\" height=\"16\"><rect width=\"16\" height=\"16\" fill=\"#2266aa\"/></svg>", 16f, 16f)
            }
            fixture.root.addView(row, FrameLayout.LayoutParams(640, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        fun bind(key: Long = 94, diagram: app.smallthingz.alldoc.core.MarkdownDiagram = original,
            zoom: Float = 1f, source: Boolean = false, active: Boolean = true) {
            row.bind(key, diagram, source, false, zoom, Color.BLACK, Color.WHITE, active,
                ThemeSettings(ReadingMode.ORIGINAL), {}, { ready.incrementAndGet() })
        }
        try {
            fixture.await("attached presentation row") { row.width == 640 && row.isAttachedToWindow }
            for (boundary in listOf("content", "owner", "zoom", "appearance", "Source", "width", "detach", "release")) {
                fixture.onMain { bind() }
                fixture.await("accepted $boundary baseline") { visibleBitmap(row) != null && settledHierarchy(row) }
                lateinit var accepted: Bitmap
                var priorCalls = 0
                var priorReady = 0
                fixture.onMain {
                    accepted = requireNotNull(visibleBitmap(row))
                    priorCalls = calls.get(); priorReady = ready.get()
                    row.setActive(false, retainCompletedPresentation = true)
                    assertSame(accepted, visibleBitmap(row))
                    when (boundary) {
                        "content" -> bind(diagram = replacement, active = false)
                        "owner" -> bind(key = 95, active = false)
                        "zoom" -> bind(zoom = 1.5f, active = false)
                        "appearance" -> row.updateAppearance(ThemeSettings(ReadingMode.INVERT))
                        "Source" -> bind(source = true, active = false)
                        "width" -> row.layoutParams = row.layoutParams.apply { width = 448 }
                        "detach" -> fixture.root.removeView(row)
                        "release" -> row.release()
                    }
                }
                if (boundary == "width") fixture.await("paused width changed") { row.width == 448 }
                fixture.onMain {
                    assertTrue("$boundary releases the accepted allocation", accepted.isRecycled)
                    assertNull(visibleBitmap(row))
                    row.setActive(false, retainCompletedPresentation = true)
                    assertNull("A retired presentation cannot be resurrected", visibleBitmap(row))
                    assertEquals("Inactive boundaries cannot start producers", priorCalls, calls.get())
                    assertEquals(priorReady, ready.get())
                    if (boundary == "detach") fixture.root.addView(row,
                        FrameLayout.LayoutParams(640, FrameLayout.LayoutParams.WRAP_CONTENT))
                    if (boundary == "width") row.layoutParams = row.layoutParams.apply { width = 640 }
                    bind()
                }
                fixture.await("active recovery after $boundary") { visibleBitmap(row) != null && settledHierarchy(row) }
                fixture.onMain { assertNotSame(accepted, visibleBitmap(row)) }
            }
        } finally { fixture.cleanup { row.release(); fixture.root.removeView(row) } }
    }

    @Test fun appearanceModalRethemesCompletedSvgAndRevokesChangedIdentity() = readerCase("appearance-modal-completed-svg") { fixture ->
        val diagram = markdown("mermaid", mermaid()).diagrams().single()
        val changed = markdown("mermaid", mermaid(alternate = true)).diagrams().single()
        val jobField = NativeMarkdownDiagramRow::class.java.getDeclaredField("job").apply { isAccessible = true }
        val graphicField = NativeMarkdownDiagramRow::class.java.getDeclaredField("retainedGraphic").apply { isAccessible = true }
        val calls = AtomicInteger()
        val ready = AtomicInteger()
        lateinit var row: NativeMarkdownDiagramRow
        fixture.onMain { activity ->
            fixture.root.removeView(fixture.view)
            row = NativeMarkdownDiagramRow(activity, fixture.scope, HorizontalScrollView(activity).apply { addView(TextView(activity)) }) { _, source, _, signal ->
                check(Looper.myLooper() != Looper.getMainLooper())
                signal.throwIfCanceled()
                calls.incrementAndGet()
                val color = if (source == changed.source) "#00ff00" else "#ff0000"
                DiagramGraphic("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"16\" height=\"16\"><rect width=\"16\" height=\"16\" fill=\"$color\"/></svg>", 16f, 16f)
            }
            fixture.root.addView(row, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        fun bind(key: Long = 53, replacement: Boolean = false, active: Boolean = true, inverted: Boolean = false) {
            val settings = ThemeSettings(if (inverted) ReadingMode.INVERT else ReadingMode.ORIGINAL)
            val colors = DocumentColors.palette(settings)
            row.bind(key, if (replacement) changed else diagram, false, false, 1f,
                colors.foreground, colors.background, active, settings, {}, { ready.incrementAndGet() })
        }
        try {
            fixture.await("attached modal projection row") { row.width > 0 && row.isAttachedToWindow }
            fixture.onMain { bind() }
            fixture.await("completed original modal projection") { ready.get() == 1 && visibleBitmap(row) != null && jobField.get(row) == null }
            fixture.onMain {
                val raster = requireNotNull(visibleBitmap(row))
                val graphic = requireNotNull(graphicField.get(row))
                assertEquals(Color.RED, raster.getPixel(0, 0))
                row.setActive(false, retainCompletedGraphic = true)
                assertTrue("Appearance retires its original pixel allocation", raster.isRecycled)
                row.updateAppearance(ThemeSettings(ReadingMode.INVERT))
                bind(active = false, inverted = true)
                assertSame("Palette rebind retains only the completed SVG", graphic, graphicField.get(row))
                assertNull(visibleBitmap(row))
                assertNull("Inactive appearance changes cannot launch raster or engine work", jobField.get(row))
                assertEquals(1, calls.get())
                row.setActive(true)
            }
            fixture.await("new appearance raster from retained SVG") { ready.get() == 2 && visibleBitmap(row) != null && jobField.get(row) == null }
            fixture.onMain {
                assertEquals("Changing Appearance must not invoke the engine again", 1, calls.get())
                assertEquals("The retained SVG is re-rastered using the selected colors", Color.CYAN, requireNotNull(visibleBitmap(row)).getPixel(0, 0))
            }
            for ((key, replacement) in listOf(53L to true, 54L to true)) {
                val priorCalls = calls.get()
                val priorReady = ready.get()
                fixture.onMain {
                    row.setActive(false, retainCompletedGraphic = true)
                    assertNotNull(graphicField.get(row))
                    bind(key, replacement, active = false, inverted = true)
                    assertNull("A changed source or owner revokes retained content while inactive", graphicField.get(row))
                    assertNull(jobField.get(row))
                    row.setActive(true)
                }
                fixture.await("replacement identity owns its modal projection") {
                    ready.get() == priorReady + 1 && visibleBitmap(row) != null && jobField.get(row) == null
                }
                fixture.onMain {
                    assertEquals(priorCalls + 1, calls.get())
                    assertEquals(Color.MAGENTA, requireNotNull(visibleBitmap(row)).getPixel(0, 0))
                }
            }
        } finally { fixture.cleanup { row.release(); fixture.root.removeView(row) } }
    }

    @Test fun appearanceModalCancelsPendingRenderWithoutRetainingItsLateResult() = readerCase("appearance-modal-pending-cancel") { fixture ->
        val diagram = markdown("mermaid", mermaid()).diagrams().single()
        val jobField = NativeMarkdownDiagramRow::class.java.getDeclaredField("job").apply { isAccessible = true }
        val graphicField = NativeMarkdownDiagramRow::class.java.getDeclaredField("retainedGraphic").apply { isAccessible = true }
        val calls = AtomicInteger()
        val ready = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val returned = AtomicBoolean()
        val pendingSignal = AtomicReference<CancellationSignal?>()
        var pendingJob: Job? = null
        lateinit var row: NativeMarkdownDiagramRow
        fixture.onMain { activity ->
            fixture.root.removeView(fixture.view)
            row = NativeMarkdownDiagramRow(activity, fixture.scope, HorizontalScrollView(activity).apply { addView(TextView(activity)) }) { _, _, _, signal ->
                check(Looper.myLooper() != Looper.getMainLooper())
                val first = calls.incrementAndGet() == 1
                if (first) {
                    pendingSignal.set(signal)
                    entered.countDown()
                    release.await()
                    // Deliberately return after cancellation to exercise stale-result rejection.
                } else signal.throwIfCanceled()
                val color = if (first) "#ff0000" else "#0000ff"
                val graphic = DiagramGraphic("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"16\" height=\"16\"><rect width=\"16\" height=\"16\" fill=\"$color\"/></svg>", 16f, 16f)
                if (first) returned.set(true)
                graphic
            }
            fixture.root.addView(row, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        try {
            fixture.await("attached modal cancellation row") { row.width > 0 && row.isAttachedToWindow }
            fixture.onMain {
                row.bind(55, diagram, false, false, 1f, Color.BLACK, Color.WHITE, true,
                    ThemeSettings(ReadingMode.ORIGINAL), {}, { ready.incrementAndGet() })
                pendingJob = jobField.get(row) as Job
            }
            fixture.await("pending renderer entered") { entered.count == 0L }
            fixture.onMain {
                row.setActive(false, retainCompletedGraphic = true)
                assertTrue(requireNotNull(pendingSignal.get()).isCanceled)
                assertTrue(requireNotNull(pendingJob).isCancelled)
                assertNull(jobField.get(row))
                assertNull(visibleBitmap(row))
                assertNull("Only completed graphics are eligible", graphicField.get(row))
            }
            release.countDown()
            runBlocking { requireNotNull(pendingJob).join() }
            fixture.onMain {
                assertTrue("The obsolete renderer actually returned", returned.get())
                assertEquals("The obsolete completion cannot publish", 0, ready.get())
                assertNull("The obsolete result cannot become a retained graphic", graphicField.get(row))
                row.setActive(true)
            }
            fixture.await("fresh result after cancelled modal work") { ready.get() == 1 && visibleBitmap(row) != null && jobField.get(row) == null }
            fixture.onMain {
                assertEquals(2, calls.get())
                assertEquals(Color.BLUE, requireNotNull(visibleBitmap(row)).getPixel(0, 0))
            }
        } finally {
            release.countDown()
            runBlocking { pendingJob?.join() }
            fixture.cleanup { row.release(); fixture.root.removeView(row) }
        }
    }

    @Test fun nativeBackendFailuresSettleTheRowAndExplicitRetryRenders() {
        for (lowMemory in listOf(false, true)) nativeFailureCase(lowMemory)
    }

    private fun nativeFailureCase(lowMemory: Boolean) = readerCase("native-failure-$lowMemory") { fixture ->
        lateinit var row: NativeMarkdownDiagramRow
        lateinit var failedJob: Job
        val attempts = AtomicInteger()
        val injected = AtomicInteger()
        val ready = AtomicInteger()
        val observed = AtomicReference<Throwable?>()
        val failure: Throwable = if (lowMemory) OutOfMemoryError("Owned finite native allocation failure")
            else IOException("Owned native layout failure", IllegalStateException("Owned nested layout cause")).apply {
                addSuppressed(IOException("Owned suppressed layout detail"))
            }
        lateinit var diagnostic: String
        val source = markdown("mermaid", mermaid()).diagrams().single()
        val backend = object : DiagramLayoutBackend {
            override val identity = DiagramBackendIdentity("owned-row-failure-$lowMemory", "1", 1, 1)
            override fun layout(request: DiagramLayoutRequest, signal: CancellationSignal): DiagramLayoutResult {
                check(Looper.myLooper() != Looper.getMainLooper())
                injected.incrementAndGet()
                throw failure
            }
        }
        val jobField = NativeMarkdownDiagramRow::class.java.getDeclaredField("job").apply { isAccessible = true }
        fixture.onMain { activity ->
            fixture.root.removeView(fixture.view)
            row = NativeMarkdownDiagramRow(activity, fixture.scope, HorizontalScrollView(activity).apply {
                addView(TextView(activity).apply { text = source.source; setTextIsSelectable(true) })
            }) { context, text, engine, signal ->
                if (attempts.incrementAndGet() != 1) DiagramRenderer.render(context, text, engine, signal)
                else try { DiagramRenderer.renderWithBackend(context, text, engine, signal, backend) }
                catch (error: Throwable) { observed.set(error); throw error }
            }
            fixture.root.addView(row, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        fun bind(sourceVisible: Boolean) {
            row.bind(61, source, sourceVisible, false, 1f, Color.BLACK, Color.WHITE, true,
                ThemeSettings(ReadingMode.ORIGINAL), { bind(!sourceVisible) }, { ready.incrementAndGet() })
        }
        try {
            fixture.await("attached native-failure row") { row.width > 0 && row.isAttachedToWindow }
            fixture.onMain { bind(false); failedJob = jobField.get(row) as Job }
            fixture.await("settled native failure") {
                failedJob.isCompleted && ready.get() == 1 && visibleText(row).any { it.text.toString() == "Diagram could not be rendered." }
            }
            fixture.onMain {
                assertFalse(failedJob.isCancelled)
                assertTrue(fixture.scope.coroutineContext[Job]?.isActive == true)
                assertEquals(1, attempts.get()); assertEquals(1, injected.get())
                assertNull(visibleBitmap(row))
                assertSame("The facade preserves the native failure", failure, observed.get())
                diagnostic = if (lowMemory) "There wasn't enough memory to render this diagram. Retry or show the source."
                    else failure.stackTraceToString()
                assertEquals(diagnostic, failureMessage(row))
                if (!lowMemory) {
                    assertTrue(diagnostic.contains("Caused by: java.lang.IllegalStateException: Owned nested layout cause"))
                    assertTrue(diagnostic.contains("Suppressed: java.io.IOException: Owned suppressed layout detail"))
                }
                assertTrue(button(row, "Retry diagram").isEnabled)
                assertTrue(button(row, "Show diagram error details").performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            }
            fixture.await("expanded native failure") { visibleText(row).any { it.text.toString() == diagnostic } }
            fixture.onMain {
                val details = visibleText(row).single { it.text.toString() == diagnostic }
                assertTrue(details is NativeText)
                assertTrue(details.isTextSelectable)
                assertEquals(View.ACCESSIBILITY_LIVE_REGION_NONE, details.accessibilityLiveRegion)
                assertEquals(diagnostic, details.createAccessibilityNodeInfo().text.toString())
                assertEquals("Only the concise status is announced", 1, visibleText(row).count {
                    it.accessibilityLiveRegion == View.ACCESSIBILITY_LIVE_REGION_POLITE &&
                        it.text.toString() == "Diagram could not be rendered."
                })
                assertTrue(button(row, "Show source").performClick())
            }
            fixture.await("canonical source after native failure") { visibleText(row).any { it.text.toString() == source.source } }
            fixture.onMain {
                assertEquals(1, attempts.get())
                assertTrue(button(row, "Show diagram").performClick())
                assertEquals("Returning to the diagram does not silently retry", 1, attempts.get())
                assertTrue(button(row, "Retry diagram").performClick())
            }
            fixture.await("real native image after explicit retry") {
                attempts.get() == 2 && visibleBitmap(row) != null && jobField.get(row) == null
            }
            fixture.onMain {
                assertEquals(source.source, (row.sourceScroll.getChildAt(0) as TextView).text.toString())
                assertFalse(visibleText(row).any { it.text.toString() == "Diagram could not be rendered." })
                assertTrue(fixture.scope.coroutineContext[Job]?.isActive == true)
            }
        } finally { fixture.cleanup { row.release(); fixture.root.removeView(row) } }
    }

    @Test fun queuedNativeMissUsesCompletedSvgWithoutReleasingAnotherLayoutsAdmission() =
        readerCase("native-waiting-svg-recheck") { fixture ->
            val context = fixture.root.context.applicationContext
            val nonce = SystemClock.elapsedRealtimeNanos()
            val source = "flowchart LR\n A[Queued $nonce] --> B[Complete]"
            val blockerSource = "flowchart LR\n A[Held $nonce] --> B[Complete]"
            val followupSource = "flowchart LR\n A[Followup $nonce] --> B[Complete]"
            val requestEntered = CountDownLatch(1)
            val releaseRequest = CountDownLatch(1)
            val blockerEntered = AtomicBoolean(false)
            val targetDispatches = AtomicInteger()
            val followupDispatches = AtomicInteger()
            val svg = "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"29\" height=\"17\" viewBox=\"0 0 29 17\"><rect width=\"29\" height=\"17\" fill=\"#336699\"/></svg>"
            val backend = object : DiagramLayoutBackend {
                override val identity = DiagramBackendIdentity("owned-queued-$nonce", "1", 1, 1)
                override fun layout(request: DiagramLayoutRequest, signal: CancellationSignal): DiagramLayoutResult {
                    when (request.source) {
                        blockerSource -> { blockerEntered.set(true); requestEntered.countDown(); releaseRequest.await() }
                        source -> targetDispatches.incrementAndGet()
                        followupSource -> followupDispatches.incrementAndGet()
                    }
                    return DiagramLayoutResult(DiagramSvgPayload.fromString(svg), 29f, 17f, DiagramLayoutSemantics.Unavailable("unsupported_diagram"))
                }
            }
            val lookup = requireNotNull(DiagramSvgReuse.probe(context, source, "mermaid", DiagramLayoutIdentity(backend.identity, null)))
            assertNull(lookup.cached())
            val workerJob = SupervisorJob()
            val worker = CoroutineScope(workerJob + Dispatchers.IO)
            val blockerSignal = CancellationSignal()
            val targetSignal = CancellationSignal()
            val cancelledSignal = CancellationSignal()
            val seedSignal = CancellationSignal()
            val followupSignal = CancellationSignal()
            val targetThread = AtomicReference<Thread?>()
            val cancelledThread = AtomicReference<Thread?>()
            val blockerResult = AtomicReference<DiagramGraphic?>()
            val targetResult = AtomicReference<DiagramGraphic?>()
            val followupResult = AtomicReference<DiagramGraphic?>()
            fun waitingForAdmission(thread: Thread?): Boolean {
                if (thread?.state != Thread.State.TIMED_WAITING) return false
                val frames = thread.stackTrace
                return frames.any { it.className == "java.util.concurrent.Semaphore" && it.methodName == "tryAcquire" } &&
                    frames.any { it.className == DiagramRenderer::class.java.name }
            }
            var seed: DiagramGraphic? = null
            var seedBitmap: Bitmap? = null
            try {
                val blocker = worker.async {
                    try { DiagramRenderer.renderWithBackend(context, blockerSource, "mermaid", blockerSignal, backend).also(blockerResult::set) }
                    finally { requestEntered.countDown() }
                }
                requestEntered.await()
                assertTrue("The blocker must enter native layout, not fail before admission", blockerEntered.get())
                val target = worker.async {
                    targetThread.set(Thread.currentThread())
                    DiagramRenderer.renderWithBackend(context, source, "mermaid", targetSignal, backend).also(targetResult::set)
                }
                val cancelled = worker.async {
                    cancelledThread.set(Thread.currentThread())
                    try { DiagramRenderer.renderWithBackend(context, source, "mermaid", cancelledSignal, backend).close(); null }
                    catch (failure: Exception) { failure }
                }
                var sawTargetWait = false
                var sawCancelledWait = false
                while (!sawTargetWait || !sawCancelledWait) {
                    sawTargetWait = sawTargetWait || waitingForAdmission(targetThread.get())
                    sawCancelledWait = sawCancelledWait || waitingForAdmission(cancelledThread.get())
                    assertFalse("The unpublished target must still be pending", target.isCompleted)
                    assertFalse("The unpublished cancellation target must still be pending", cancelled.isCompleted)
                    if (!sawTargetWait || !sawCancelledWait) Thread.sleep(5)
                }
                cancelledSignal.cancel()
                assertTrue(runBlocking { cancelled.await() } is android.os.OperationCanceledException)
                val description = DiagramTextDescription.Available("Owned completed queued SVG")
                val publisher = requireNotNull(lookup.publisher(DiagramSvgPayload.fromString(svg), 29f, 17f, description, null))
                seed = DiagramGraphic(svg, 29f, 17f, description, onRasterReady = publisher,
                    retainedSourceUtf16Bytes = source.length.toLong() * 2L)
                seedBitmap = requireNotNull(seed).raster(29, seedSignal)
                assertEquals(Color.rgb(51, 102, 153), requireNotNull(seedBitmap).getPixel(14, 8))
                assertEquals(description, requireNotNull(lookup.cached()).description)
                runBlocking { target.await() }.use { accepted ->
                    assertEquals(1L, releaseRequest.count)
                    assertFalse(blocker.isCompleted)
                    assertNotSame(seed, accepted)
                    assertEquals(description, accepted.textDescription)
                    assertEquals(29f, accepted.width, 0f); assertEquals(17f, accepted.height, 0f)
                    val replay = accepted.raster(29, targetSignal)
                    try { assertNotSame(seedBitmap, replay); assertTrue(requireNotNull(seedBitmap).sameAs(replay)) }
                    finally { replay.recycle() }
                }
                assertEquals("The completed cache result must skip native dispatch", 0, targetDispatches.get())
                val followupThread = AtomicReference<Thread?>()
                val followup = worker.async {
                    followupThread.set(Thread.currentThread())
                    DiagramRenderer.renderWithBackend(context, followupSource, "mermaid", followupSignal, backend).also(followupResult::set)
                }
                while (!waitingForAdmission(followupThread.get())) {
                    assertFalse(blocker.isCompleted)
                    assertFalse("Cache return cannot release the unrelated owner's permit", followup.isCompleted)
                    Thread.sleep(5)
                }
                assertEquals(0, followupDispatches.get())
                assertEquals(1L, releaseRequest.count)
                releaseRequest.countDown()
                runBlocking { blocker.await() }.close()
                runBlocking { followup.await() }.use { assertTrue(it.width > 0f && it.height > 0f) }
                assertEquals(1, followupDispatches.get())
            } finally {
                blockerSignal.cancel(); targetSignal.cancel(); cancelledSignal.cancel(); seedSignal.cancel(); followupSignal.cancel()
                releaseRequest.countDown()
                try { runBlocking { workerJob.children.toList().forEach { it.join() } } }
                finally {
                    worker.cancel()
                    try { blockerResult.get()?.close() }
                    finally {
                        try { targetResult.get()?.close() }
                        finally {
                            try { followupResult.get()?.close() }
                            finally { try { seedBitmap?.recycle() } finally { seed?.close() } }
                        }
                    }
                }
            }
        }

    @Test fun cancellationAfterNativeLayoutRejectsTheResultAndKeepsCacheAndAdmissionRecoverable() =
        readerCase("native-layout-cancel") { fixture ->
            val context = fixture.root.context.applicationContext
            val nonce = SystemClock.elapsedRealtimeNanos()
            val source = "flowchart LR\n A[Cancelled $nonce] --> B[Complete]"
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val calls = AtomicInteger()
            val svg = "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"29\" height=\"17\" viewBox=\"0 0 29 17\"><rect width=\"29\" height=\"17\" fill=\"#336699\"/></svg>"
            val backend = object : DiagramLayoutBackend {
                override val identity = DiagramBackendIdentity("owned-post-layout-$nonce", "1", 1, 1)
                override fun layout(request: DiagramLayoutRequest, signal: CancellationSignal): DiagramLayoutResult {
                    if (calls.incrementAndGet() == 1) { entered.countDown(); release.await() }
                    // Deliberately return a successful result after cancellation; the facade owns admission.
                    return DiagramLayoutResult(DiagramSvgPayload.fromString(svg), 29f, 17f, DiagramLayoutSemantics.Unavailable("unsupported_diagram"))
                }
            }
            val lookup = requireNotNull(DiagramSvgReuse.probe(context, source, "mermaid", DiagramLayoutIdentity(backend.identity, null)))
            val workerJob = SupervisorJob()
            val worker = CoroutineScope(workerJob + Dispatchers.IO)
            val signal = CancellationSignal()
            val pending = worker.async {
                try { DiagramRenderer.renderWithBackend(context, source, "mermaid", signal, backend).close(); null }
                catch (failure: Exception) { failure }
                finally { entered.countDown() }
            }
            try {
                entered.await()
                assertEquals("The owned request must reach native layout before cancellation", 1, calls.get())
                signal.cancel()
                release.countDown()
                assertTrue(runBlocking { pending.await() } is android.os.OperationCanceledException)
                assertNull("A discarded native result cannot publish reusable SVG", lookup.cached())
                val freshSignal = CancellationSignal()
                DiagramRenderer.renderWithBackend(context, source, "mermaid", freshSignal, backend).use { graphic ->
                    val bitmap = graphic.raster(29, freshSignal)
                    try { assertEquals(Color.rgb(51, 102, 153), bitmap.getPixel(14, 8)) }
                    finally { bitmap.recycle() }
                }
                assertEquals(2, calls.get())
                assertNotNull(lookup.cached())
                DiagramRenderer.renderWithBackend(context, source, "mermaid", freshSignal, backend).close()
                assertEquals("Completed native SVG is reused without another layout", 2, calls.get())
                val cancelledHit = CancellationSignal().apply { cancel() }
                try { DiagramRenderer.renderWithBackend(context, source, "mermaid", cancelledHit, backend).close(); fail("Cancelled cache hit returned") }
                catch (_: android.os.OperationCanceledException) { }
                assertEquals(2, calls.get())
            } finally {
                signal.cancel(); release.countDown()
                try { runBlocking { pending.join() } } finally { worker.cancel() }
            }
        }

    @Test fun cancelledNativeAdmissionSkipsBackendAndRecovers() = readerCase("native-cancel-before-admission") { fixture ->
        val context = fixture.root.context.applicationContext
        val calls = AtomicInteger()
        val source = "flowchart LR\n A[Admission ${SystemClock.elapsedRealtimeNanos()}] --> B[Complete]"
        val svg = "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"29\" height=\"17\" viewBox=\"0 0 29 17\"><rect width=\"29\" height=\"17\" fill=\"#336699\"/></svg>"
        val backend = object : DiagramLayoutBackend {
            override val identity = DiagramBackendIdentity("owned-pre-cancel", "1", 1, 1)
            override fun layout(request: DiagramLayoutRequest, signal: CancellationSignal): DiagramLayoutResult {
                calls.incrementAndGet()
                return DiagramLayoutResult(DiagramSvgPayload.fromString(svg), 29f, 17f, DiagramLayoutSemantics.Unavailable("unsupported_diagram"))
            }
        }
        val cancelled = CancellationSignal().apply { cancel() }
        try { DiagramRenderer.renderWithBackend(context, source, "mermaid", cancelled, backend).close(); fail("Cancelled admission returned") }
        catch (_: android.os.OperationCanceledException) { }
        assertEquals(0, calls.get())
        DiagramRenderer.renderWithBackend(context, source, "mermaid", CancellationSignal(), backend).use { graphic ->
            val bitmap = graphic.raster(29, CancellationSignal())
            try { assertEquals(Color.rgb(51, 102, 153), bitmap.getPixel(14, 8)) }
            finally { bitmap.recycle() }
        }
        assertEquals(1, calls.get())
    }

    @Test fun focusedDiagnosticOwnsSelectionKeysAndCanonicalSourceKeepsDocumentFallback() = readerCase("focusedDiagnosticOwnsSelectionKeysAndCanonicalSourceKeepsDocumentFallback") { fixture ->
        val source = "flowchart LR\n a[\"Owned keyboard diagnostic\""
        val flow = markdown("mermaid", source)
        fixture.bind(42, flow)
        fixture.awaitError()
        lateinit var details: TextView
        lateinit var diagnostic: String
        lateinit var documentSelection: NativeTextSelection
        fixture.onMain {
            val row = all(fixture.view).filterIsInstance<NativeMarkdownDiagramRow>().single()
            diagnostic = failureMessage(row)
            assertTrue(diagnostic.contains("Parse error"))
            assertNotEquals("Diagnostic and document are deliberately different copy targets", flow.plainText, diagnostic)
            assertTrue(button(row, "Show diagram error details").performClick())
            details = all(row).filterIsInstance<TextView>().single { it.text.toString() == diagnostic }
            documentSelection = NativeReaderTextView::class.java.getDeclaredField("selection").apply {
                isAccessible = true
            }.get(fixture.view) as NativeTextSelection
        }
        fixture.assertDetails(diagnostic, expanded = true)
        fixture.await("owned reader keyboard window") { fixture.view.hasWindowFocus() && details.isShown }
        val sentinel = "Owned diagram keyboard clipboard ${SystemClock.uptimeMillis()}"
        var previous: ClipData? = null
        var clipboardOwned = false
        var outside: View? = null
        try {
            fixture.onMain { activity ->
                outside = nativeControlButton(activity, "Owned outside reader") {}.also {
                    fixture.root.addView(it, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT, android.view.Gravity.BOTTOM or android.view.Gravity.END))
                }
            }
            fixture.await("laid-out owned focus sibling") { outside?.let { it.isAttachedToWindow && it.width > 0 && it.height > 0 } == true }
            fixture.onMain { activity ->
                val clipboard = activity.getSystemService(ClipboardManager::class.java)
                previous = clipboard.primaryClip
                check(previous?.let { clip -> (0 until clip.itemCount).all {
                    val item = clip.getItemAt(it)
                    item.text != null && item.uri == null && item.intent == null
                } } != false) { "Keyboard copy fixture requires a restorable plain-text clipboard" }
                clipboard.setPrimaryClip(ClipData.newPlainText(sentinel, sentinel))
                clipboardOwned = true
                assertTrue(details.isTextSelectable)
                assertTrue(details.requestFocusFromTouch())
                assertSame(details, fixture.view.findFocus())
                assertFalse(documentSelection.hasSelection())

                val downTime = SystemClock.uptimeMillis()
                assertTrue(dispatchSelectionKey(activity, selectionKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, downTime)))
                assertEquals("Select All begins at the diagnostic's first character", 0, details.selectionStart)
                assertEquals("Select All ends at the diagnostic's last character", diagnostic.length, details.selectionEnd)
                assertFalse("Diagnostic Select All must not select canonical Markdown", documentSelection.hasSelection())
                dispatchSelectionKey(activity, selectionKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, downTime, 1))
                dispatchSelectionKey(activity, selectionKey(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A, downTime))
                assertEquals(0, details.selectionStart)
                assertEquals(diagnostic.length, details.selectionEnd)
                assertFalse("Repeated native keys must not arm document selection", documentSelection.hasSelection())
                assertTrue(selectionChord(activity, KeyEvent.KEYCODE_C))
                assertEquals("Copy must publish the exact full diagnostic, not canonical source", diagnostic,
                    clipboard.primaryClip?.getItemAt(0)?.text?.toString())
                assertSame("Native Copy retains its selectable owner", details, fixture.view.findFocus())
                assertTrue("Global reset zoom remains a reader command with native text focused",
                    selectionChord(activity, KeyEvent.KEYCODE_0))

                // Return without sending any event to the native child. Entry itself must retire
                // the parent's old held press, while leaving its canonical selection intact.
                assertTrue(fixture.view.requestFocusFromTouch())
                val held = SystemClock.uptimeMillis()
                assertTrue(dispatchSelectionKey(activity, selectionKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, held)))
                assertTrue(documentSelection.hasSelection())
                assertTrue(details.requestFocusFromTouch())
                assertTrue(fixture.view.requestFocusFromTouch())
                assertFalse("A document repeat cannot survive a native-selection focus boundary",
                    dispatchSelectionKey(activity, selectionKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, held, 1)))
                assertFalse("The retired document press cannot consume its later release",
                    dispatchSelectionKey(activity, selectionKey(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A, held)))
                assertTrue("Key retirement preserves the document selection itself", documentSelection.hasSelection())
                assertTrue(button(fixture.view, "Show source").performClick())
            }
            fixture.await("canonical source keyboard owner") {
                visibleText(fixture.view).any { it.text.toString() == source }
            }
            fixture.onMain { activity ->
                val text = visibleText(fixture.view).single { it.text.toString() == source }
                assertFalse("Canonical source uses document selection, not native local selection", text.isTextSelectable)
                assertTrue(text.createAccessibilityNodeInfo().actionList.any { it.label == "Start selection here" })
                assertTrue("The actual source child can own keyboard focus", text.requestFocusFromTouch())
                assertSame(text, fixture.view.findFocus())
                assertTrue("The canonical child retains document Select All", selectionChord(activity, KeyEvent.KEYCODE_A))
                assertTrue(documentSelection.hasSelection())
                val toggle = button(fixture.view, "Show diagram")
                assertTrue(toggle.requestFocusFromTouch())
                assertTrue("Reader controls retain the document-selection fallback", selectionChord(activity, KeyEvent.KEYCODE_C))
                val clipboard = activity.getSystemService(ClipboardManager::class.java)
                assertEquals("Document Copy retains the exact canonical source", flow.plainText,
                    clipboard.primaryClip?.getItemAt(0)?.text?.toString())

                // The reader itself need not receive onFocusChanged when a real child leaves.
                // Exercise that route with an ordinary sibling in this same owned Activity.
                assertTrue(text.requestFocusFromTouch())
                val held = SystemClock.uptimeMillis()
                assertTrue(dispatchSelectionKey(activity, selectionKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, held)))
                assertTrue(requireNotNull(outside).requestFocusFromTouch())
                assertFalse(fixture.view.hasFocus())
                assertTrue(text.requestFocusFromTouch())
                assertFalse("Leaving the reader retires a descendant's held document shortcut",
                    dispatchSelectionKey(activity, selectionKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, held, 1)))
                assertFalse(dispatchSelectionKey(activity, selectionKey(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A, held)))
                assertTrue("A fresh press still works after returning", selectionChord(activity, KeyEvent.KEYCODE_A))
                assertTrue(selectionChord(activity, KeyEvent.KEYCODE_C))
                assertEquals(flow.plainText, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
                assertEquals("Keyboard selection cannot toggle reader chrome", 0, fixture.chromeTaps.get())
            }
        } finally { fixture.cleanup { activity ->
            outside?.let(fixture.root::removeView)
            if (clipboardOwned) {
                val clipboard = activity.getSystemService(ClipboardManager::class.java)
                val current = clipboard.primaryClip
                if (current?.itemCount == 1 && current.getItemAt(0).let {
                    it.uri == null && it.intent == null && it.text?.toString() in setOf(sentinel, diagnostic, flow.plainText)
                }) previous?.let(clipboard::setPrimaryClip) ?: clipboard.clearPrimaryClip()
            }
        } }
    }

    private fun selectionKey(action: Int, code: Int, downTime: Long, repeat: Int = 0) =
        KeyEvent(downTime, SystemClock.uptimeMillis(), action, code, repeat, KeyEvent.META_CTRL_ON)

    private fun dispatchSelectionKey(activity: ReaderTestActivity, event: KeyEvent): Boolean {
        // Mirror ViewRoot's normal dispatch followed by shortcut fallback for a fresh modified
        // DOWN. Both travel through this owned Activity/window and the real parent reader.
        // Calling TextView.onKeyShortcut directly would bypass the regression under test.
        val handled = activity.dispatchKeyEvent(event)
        return handled || (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
            !KeyEvent.isModifierKey(event.keyCode) && event.isCtrlPressed && activity.dispatchKeyShortcutEvent(event))
    }

    private fun selectionChord(activity: ReaderTestActivity, code: Int): Boolean {
        val downTime = SystemClock.uptimeMillis()
        try { return dispatchSelectionKey(activity, selectionKey(KeyEvent.ACTION_DOWN, code, downTime)) }
        finally { dispatchSelectionKey(activity, selectionKey(KeyEvent.ACTION_UP, code, downTime)) }
    }

    @Test fun verifiedSourceFailureOffersSourceWithoutRetryAndValidReplacementRenders() = readerCase("verifiedSourceFailureOffersSourceWithoutRetryAndValidReplacementRenders") { fixture ->
        val source = "flowchart LR\n a[\"Owned unclosed label\""
        val flow = markdown("mermaid", source)
        fixture.bind(14, flow)
        fixture.awaitError()
        fixture.assertErrorGeometry(retryExpected = false)
        fixture.capture("verified-source-error")
        lateinit var failedRow: NativeMarkdownDiagramRow
        lateinit var sourceFailure: Any
        lateinit var diagnostic: String
        lateinit var disclosure: NativeMaterialButtonView
        var collapsedRowHeight = 0
        val errorField = NativeMarkdownDiagramRow::class.java.getDeclaredField("error").apply { isAccessible = true }
        fixture.onMain {
            failedRow = all(fixture.view).filterIsInstance<NativeMarkdownDiagramRow>().single()
            sourceFailure = requireNotNull(errorField.get(failedRow))
            diagnostic = failureMessage(failedRow)
            collapsedRowHeight = failedRow.height
            assertTrue("Exercise the real parser's multiline diagnostic", diagnostic.contains('\n'))
            assertTrue("The parser detail identifies the source failure", diagnostic.contains("Parse error"))
            disclosure = button(failedRow, "Show diagram error details")
            assertTrue(disclosure.requestFocusFromTouch())
            assertTrue(fixture.view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER)))
            assertEquals("A held confirm key must not expand early", "Show diagram error details", disclosure.contentDescription.toString())
            assertTrue(fixture.view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER)))
            assertSame("Expanding retains the focused control", disclosure, fixture.view.findFocus())
        }
        fixture.assertDetails(diagnostic, expanded = true)
        fixture.onMain {
            assertSame("Expansion retains the actual virtualized row", failedRow,
                all(fixture.view).filterIsInstance<NativeMarkdownDiagramRow>().single())
            assertTrue("The reader measures the expanded diagnostic into its row", failedRow.height > collapsedRowHeight)
            val details = all(failedRow).filterIsInstance<TextView>().single { it.text.toString() == diagnostic }
            assertTrue("The measured row contains every diagnostic line", bounds(failedRow).contains(bounds(details)))
            val announced = all(fixture.view).count {
                val node = it.createAccessibilityNodeInfo()
                node.isVisibleToUser && (node.text?.toString() == diagnostic || node.contentDescription?.toString() == diagnostic)
            }
            assertEquals("The full diagnostic is exposed as one accessibility node", 1, announced)
        }
        fixture.capture("verified-source-details")
        fixture.bindAppearance(14, flow, ThemeSettings(ReadingMode.INVERT))
        fixture.assertErrorGeometry(retryExpected = false)
        fixture.assertDetails(diagnostic, expanded = true)
        fixture.onMain {
            assertSame("Palette updates must retain the attached error row", failedRow,
                all(fixture.view).filterIsInstance<NativeMarkdownDiagramRow>().single())
            assertSame("A palette change cannot retry or replace the source failure", sourceFailure, errorField.get(failedRow))
            assertNull("Source failure must not start another renderer job",
                NativeMarkdownDiagramRow::class.java.getDeclaredField("job").apply { isAccessible = true }.get(failedRow))
            assertSame(disclosure, button(failedRow, "Hide diagram error details"))
            assertSame("Appearance updates retain disclosure focus", disclosure, fixture.view.findFocus())
            assertTrue(fixture.view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER)))
            assertEquals("Collapse also waits for key release", "Hide diagram error details", disclosure.contentDescription.toString())
            assertTrue(fixture.view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER)))
            assertSame(disclosure, fixture.view.findFocus())
        }
        fixture.assertDetails(diagnostic, expanded = false)
        fixture.onMain {
            assertTrue(requireNotNull(disclosure.createAccessibilityNodeInfo()).actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
            assertTrue(disclosure.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
        }
        fixture.assertDetails(diagnostic, expanded = true)
        fixture.onMain { assertTrue(disclosure.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null)) }
        fixture.assertDetails(diagnostic, expanded = false)
        fixture.onMain {
            assertNull(visibleBitmap(fixture.view))
            val retry = all(fixture.view).filterIsInstance<NativeMaterialButtonView>().single { it.label.getText() == "Retry diagram" }
            assertFalse("A source error must not expose Retry to accessibility", retry.createAccessibilityNodeInfo()?.isVisibleToUser == true)
            val control = button(fixture.view, "Show source")
            assertTrue(control.isEnabled)
            assertTrue(control.requestFocusFromTouch())
            assertTrue(fixture.view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER)))
            assertTrue(fixture.view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER)))
        }
        fixture.await("canonical failed diagram source") {
            visibleText(fixture.view).any { it.text.toString() == source }
        }
        fixture.onMain {
            val text = visibleText(fixture.view).single { it.text.toString() == source }
            assertTrue("Failed source remains selectable", text.createAccessibilityNodeInfo().actionList.any { it.label == "Start selection here" })
            assertEquals("Source recovery must not toggle reader chrome", 0, fixture.chromeTaps.get())
            assertFalse("Source mode hides the error disclosure", disclosure.isShown)
            assertFalse("Source mode cannot expose diagnostic details to accessibility",
                all(fixture.view).filterIsInstance<TextView>().any {
                    it.text.toString() == diagnostic && it.createAccessibilityNodeInfo().isVisibleToUser
                })
        }
        fixture.capture("verified-source-visible")
        val corrected = markdown("mermaid", mermaid())
        fixture.bind(14, corrected)
        fixture.await("corrected source preserves the reader's source mode") {
            visibleText(fixture.view).any { it.text.toString() == corrected.diagrams().single().source }
        }
        fixture.onMain {
            assertNull("Same-key source correction must preserve source mode", visibleBitmap(fixture.view))
            assertTrue(button(fixture.view, "Show diagram").performClick())
        }
        fixture.awaitImage()
        fixture.assertColors(redBlue = true)
        fixture.onMain {
            assertFalse(visibleText(fixture.view).any { it.text.toString().startsWith("Diagram could not be rendered.") })
            assertFalse(all(fixture.view).filterIsInstance<NativeMaterialButtonView>().any { it.isShown && it.label.getText() == "Retry diagram" })
        }
        fixture.capture("verified-source-replaced")
        fixture.assertDiagramHeader()
    }

    @Test fun verifiedSourceFailureSurvivesRowZoomAndSameKeyReplacementRenders() = readerCase("verifiedSourceFailureSurvivesRowZoomAndSameKeyReplacementRenders") { fixture ->
        lateinit var row: NativeMarkdownDiagramRow
        val ready = AtomicInteger()
        val invalid = markdown("mermaid", "flowchart LR\n a[\"Owned unclosed label\"").diagrams().single()
        fixture.onMain { activity ->
            fixture.root.removeView(fixture.view)
            row = NativeMarkdownDiagramRow(activity, fixture.scope, HorizontalScrollView(activity).apply { addView(TextView(activity)) })
            fixture.root.addView(row, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        try {
            fixture.await("attached source-error row") { row.width > 0 && row.isAttachedToWindow }
            fixture.onMain {
                row.bind(16, invalid, false, false, 1f, Color.BLACK, Color.WHITE, true, ThemeSettings(ReadingMode.ORIGINAL), {}, { ready.incrementAndGet() })
            }
            fixture.await("verified row source error") {
                ready.get() == 1 && visibleText(row).any { it.text.toString().startsWith("Diagram could not be rendered.") }
            }
            val diagnostic = failureMessageOnMain(fixture, row)
            fixture.onMain { assertTrue(button(row, "Show diagram error details").performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null)) }
            fixture.assertDetails(diagnostic, expanded = true, target = row)
            fixture.onMain {
                assertEquals(View.GONE, all(row).filterIsInstance<NativeMaterialButtonView>().single { it.label.getText() == "Retry diagram" }.visibility)
                // This checks the row's retained binding; the reader may recreate rows on zoom.
                row.bind(16, invalid, false, false, 1.5f, Color.BLACK, Color.WHITE, true, ThemeSettings(ReadingMode.ORIGINAL), {}, { ready.incrementAndGet() })
                assertTrue("Zoom must retain the source diagnostic", visibleText(row).any { it.text.toString() == diagnostic })
                assertFalse("Row zoom must not retry an unchanged source error", visibleText(row).any { it.text.toString() == "Rendering diagram…" })
                assertEquals(1, ready.get())
                assertNull(visibleBitmap(row))
                row.updateAppearance(ThemeSettings(ReadingMode.INVERT))
                assertTrue("Appearance must retain the same source diagnostic", visibleText(row).any { it.text.toString() == diagnostic })
                assertFalse("Appearance cannot retry invalid source", visibleText(row).any { it.text.toString() == "Rendering diagram…" })
                assertEquals(1, ready.get())
                assertEquals(View.GONE, all(row).filterIsInstance<NativeMaterialButtonView>().single { it.label.getText() == "Retry diagram" }.visibility)
            }
            fixture.assertDetails(diagnostic, expanded = true, target = row)
            fixture.onMain {
                val details = all(row).filterIsInstance<TextView>().single { it.text.toString() == diagnostic }
                assertTrue("The selectable diagnostic can own focus", details.requestFocusFromTouch())
                assertTrue(details.isFocused)
                row.setActive(false)
                assertFalse("Inactivity retires selectable diagnostic focus", details.isFocused)
                assertFalse(details.isEnabled)
                assertFalse(button(row, "Hide diagram error details").isEnabled)
                row.setActive(true)
                assertNotNull("Reactivation retains the same expanded diagnostic", button(row, "Hide diagram error details"))
                assertEquals("Focus retirement does not retry the parser failure", 1, ready.get())
            }
            fixture.onMain { assertTrue(button(row, "Hide diagram error details").performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null)) }
            fixture.assertDetails(diagnostic, expanded = false, target = row)
            // Retire a real pending confirm key across each ownership/admission boundary.
            for (boundary in listOf("source", "inactive")) {
                fixture.onMain {
                    val control = button(row, "Show diagram error details")
                    assertTrue(control.requestFocusFromTouch())
                    val down = SystemClock.uptimeMillis()
                    assertTrue(row.dispatchKeyEvent(KeyEvent(down, down, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 0)))
                    assertTrue(control.isPressed)
                    if (boundary == "source") {
                        row.bind(16, invalid, true, false, 1.5f, Color.BLACK, Color.WHITE, true,
                            ThemeSettings(ReadingMode.INVERT), {}, { ready.incrementAndGet() })
                        assertFalse("Source mode hides details", control.isShown)
                        assertFalse(control.isPressed)
                        row.bind(16, invalid, false, false, 1.5f, Color.BLACK, Color.WHITE, true,
                            ThemeSettings(ReadingMode.INVERT), {}, { ready.incrementAndGet() })
                    } else {
                        row.setActive(false)
                        assertFalse("Inactive details cannot receive input", control.isEnabled)
                        assertFalse(control.isPressed)
                        row.setActive(true)
                    }
                    assertSame(control, button(row, "Show diagram error details"))
                    assertTrue(control.requestFocusFromTouch())
                    row.dispatchKeyEvent(KeyEvent(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER, 0))
                    assertEquals("$boundary must retire the old key release", "Show diagram error details", control.contentDescription.toString())
                    assertEquals("No boundary retries the unchanged parser failure", 1, ready.get())
                }
                fixture.assertDetails(diagnostic, expanded = false, target = row)
            }
            var oldDown = 0L
            lateinit var oldControl: NativeMaterialButtonView
            fixture.onMain {
                oldControl = button(row, "Show diagram error details")
                assertTrue(oldControl.requestFocusFromTouch())
                oldDown = SystemClock.uptimeMillis()
                assertTrue(row.dispatchKeyEvent(KeyEvent(oldDown, oldDown, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 0)))
                row.bind(17, invalid, false, false, 1.5f, Color.BLACK, Color.WHITE, true,
                    ThemeSettings(ReadingMode.ORIGINAL), {}, { ready.incrementAndGet() })
                assertFalse("A new owner retires pressed state", oldControl.isPressed)
                assertFalse("Loading a new owner hides old details", oldControl.isShown)
                assertFalse(visibleText(row).any { it.text.toString() == diagnostic })
            }
            fixture.await("new document's source error") {
                ready.get() == 2 && visibleText(row).any { it.text.toString() == "Diagram could not be rendered." }
            }
            val nextDiagnostic = failureMessageOnMain(fixture, row)
            fixture.assertDetails(nextDiagnostic, expanded = false, target = row)
            fixture.onMain {
                assertSame("Rebinding exercises the same disclosure instance", oldControl, button(row, "Show diagram error details"))
                assertTrue(oldControl.requestFocusFromTouch())
                row.dispatchKeyEvent(KeyEvent(oldDown, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER, 0))
                assertEquals("A stale release cannot expand a new document's error", "Show diagram error details", oldControl.contentDescription.toString())
                assertTrue(oldControl.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                row.bind(17, markdown("mermaid", "").diagrams().single(), false, false, 1.5f,
                    Color.BLACK, Color.WHITE, true, ThemeSettings(ReadingMode.ORIGINAL), {}, { ready.incrementAndGet() })
                assertEquals("Changed source also resets expansion at the same key", "Show diagram error details", oldControl.contentDescription.toString())
                assertFalse(visibleText(row).any { it.text.toString() == nextDiagnostic })
                assertEquals(View.GONE, all(row).filterIsInstance<NativeMaterialButtonView>().single { it.label.getText() == "Retry diagram" }.visibility)
            }
            fixture.assertDetails("The diagram source is empty.", expanded = false, target = row)
            fixture.onMain {
                row.bind(17, markdown("mermaid", mermaid()).diagrams().single(), false, false, 1.5f,
                    Color.BLACK, Color.WHITE, true, ThemeSettings(ReadingMode.ORIGINAL), {}, { ready.incrementAndGet() })
                assertTrue("Changed source at the same key must render", visibleText(row).any { it.text.toString() == "Rendering diagram…" })
            }
            fixture.await("corrected same-key row result") { visibleBitmap(row) != null && ready.get() == 3 }
            fixture.assertColors(redBlue = true, target = row)
            fixture.onMain {
                assertFalse(visibleText(row).any { it.text.toString().startsWith("Diagram could not be rendered.") })
                assertEquals(View.GONE, all(row).filterIsInstance<NativeMaterialButtonView>().single { it.label.getText() == "Retry diagram" }.visibility)
            }
            // These synchronous source failures exercise retained controls without another renderer request.
            val empty = markdown("mermaid", "").diagrams().single()
            val incomplete = markdown("mermaid", mermaid()).copy(truncated = true).diagrams().single()
            for (boundary in listOf("same owner", "document", "source", "inactive", "release")) {
                fixture.onMain {
                    var previousCalls = 0
                    var currentCalls = 0
                    val owner = 31L
                    row.bind(owner, empty, false, false, 1f, Color.BLACK, Color.WHITE, true,
                        ThemeSettings(ReadingMode.ORIGINAL), { previousCalls++ }, {})
                    val control = button(row, "Show source")
                    assertTrue(control.requestFocusFromTouch())
                    val held = SystemClock.uptimeMillis()
                    assertTrue(row.dispatchKeyEvent(KeyEvent(held, held, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 0)))
                    assertTrue("$boundary starts with a real held confirm", control.isPressed)
                    if (boundary == "inactive") row.setActive(false)
                    if (boundary == "release") row.release()
                    row.bind(if (boundary == "document") owner + 1 else owner,
                        if (boundary == "source") incomplete else empty,
                        false, false, 1f, Color.BLACK, Color.WHITE, true,
                        ThemeSettings(ReadingMode.ORIGINAL), { currentCalls++ }, {})
                    assertSame("$boundary retains the same Source control", control, button(row, "Show source"))
                    assertTrue(control.requestFocusFromTouch())
                    row.dispatchKeyEvent(KeyEvent(held, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER, 0))
                    val expectedRelease = if (boundary == "same owner") 1 else 0
                    assertEquals("$boundary must not call the displaced callback", 0, previousCalls)
                    assertEquals("Only an unchanged owner may complete the held Source action", expectedRelease, currentCalls)
                    val fresh = SystemClock.uptimeMillis()
                    assertTrue(row.dispatchKeyEvent(KeyEvent(fresh, fresh, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 0)))
                    assertTrue(row.dispatchKeyEvent(KeyEvent(fresh, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER, 0)))
                    assertEquals("$boundary accepts a fresh Source confirm", expectedRelease + 1, currentCalls)
                    assertEquals(0, previousCalls)
                }
            }
        } finally { fixture.cleanup { row.release(); fixture.root.removeView(row) } }
    }

    @Test fun emptyAndIncompleteFencesAreExplicitFailures() = readerCase("emptyAndIncompleteFencesAreExplicitFailures") { fixture ->
        fixture.bind(6, markdown("mermaid", ""))
        fixture.awaitError()
        fixture.capture("empty-error")
        fixture.assertErrorGeometry(retryExpected = false)
        fixture.onMain { assertTrue(button(fixture.view, "Show diagram error details").performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null)) }
        fixture.assertDetails("The diagram source is empty.", expanded = true)
        fixture.onMain {
            assertTrue("An empty fence has a direct source diagnostic", visibleText(fixture.view).any {
                it.text.toString() == "The diagram source is empty."
            })
            assertFalse("An empty fence must not remain in renderer loading", visibleText(fixture.view).any { it.text.toString() == "Rendering diagram…" })
            assertEquals("Empty authored fences must retain a visible row", 1, fixture.view.adapter!!.itemCount)
            assertNull(visibleBitmap(fixture.view))
            assertNotNull(button(fixture.view, "Show source"))
        }
        val incomplete = markdown("mermaid", mermaid()).copy(truncated = true)
        assertFalse(incomplete.diagrams().single().complete)
        fixture.bind(7, incomplete)
        fixture.awaitError()
        fixture.capture("incomplete-error")
        fixture.assertErrorGeometry(retryExpected = false)
        fixture.onMain { assertTrue(button(fixture.view, "Show diagram error details").performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null)) }
        fixture.await("incomplete source disclosure") { visibleText(fixture.view).any { it.text.toString().contains("source is incomplete") } }
        fixture.assertDetails("The source is incomplete because the document was truncated. Open the complete document to render it.", expanded = true)
        fixture.onMain {
            assertNull(visibleBitmap(fixture.view))
            assertFalse("Retry cannot repair an unchanged truncated source", all(fixture.view).filterIsInstance<NativeMaterialButtonView>().any { it.isShown && it.label.getText() == "Retry diagram" })
            assertTrue(button(fixture.view, "Show source").performClick())
        }
        fixture.await("incomplete source available") { visibleText(fixture.view).any { it.text.toString().contains("Owned Alpha") } }
        fixture.capture("incomplete-source")
        fixture.assertSourceGeometry()
    }

    @Test fun detachAndRebindRetireBitmapsAndQueuedResults() = readerCase("detachAndRebindRetireBitmapsAndQueuedResults") { fixture ->
        fixture.bind(8, markdown("mermaid", mermaid()))
        fixture.awaitImage()
        lateinit var retiredBitmap: Bitmap
        lateinit var row: NativeMarkdownDiagramRow
        val retiredReady = AtomicInteger()
        val currentReady = AtomicInteger()
        fixture.onMain { activity ->
            retiredBitmap = requireNotNull(visibleBitmap(fixture.view))
            fixture.root.removeView(fixture.view)
            assertTrue("A detached reader row must release its image", retiredBitmap.isRecycled)
            assertNull(visibleBitmap(fixture.view))
            row = NativeMarkdownDiagramRow(activity, fixture.scope, HorizontalScrollView(activity).apply { addView(TextView(activity)) })
            fixture.root.addView(row, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        try {
            fixture.await("attached diagram row") { row.width > 0 && row.isAttachedToWindow }
            val old = markdown("mermaid", mermaid()).diagrams().single()
            val fresh = markdown("mermaid", mermaid(alternate = true)).diagrams().single()
            fixture.onMain {
                row.bind(9, old, false, false, 1f, Color.BLACK, Color.WHITE, true, ThemeSettings(ReadingMode.ORIGINAL), {}, { retiredReady.incrementAndGet() })
                assertTrue(visibleText(row).any { it.text.toString() == "Rendering diagram…" })
                // Retire in the same main-thread turn: this proves queued-result rejection without
                // claiming a particular private WebView rendering stage has already been reached.
                fixture.root.removeView(row)
                assertFalse(row.isAttachedToWindow)
                assertNull(all(row).filterIsInstance<ImageView>().single().drawable)
                row.bind(10, fresh, false, false, 1f, Color.BLACK, Color.WHITE, true, ThemeSettings(ReadingMode.ORIGINAL), {}, { currentReady.incrementAndGet() })
                fixture.root.addView(row, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
            }
            fixture.await("replacement diagram result") { visibleBitmap(row) != null && currentReady.get() > 0 }
            fixture.assertColors(redBlue = false, target = row)
            fixture.onMain {
                assertEquals("A retired queued render must not publish completion", 0, retiredReady.get())
                assertFalse(visibleText(row).any { it.text.toString().startsWith("Diagram could not be rendered.") })
            }
            fixture.capture("rebound-green-purple", row)
            fixture.assertDiagramHeader(row)
        } finally { fixture.cleanup { row.release(); fixture.root.removeView(row) } }
    }

    @Test fun appearanceChangesRethemeDiagramsWithoutRebuildingCanonicalText() = readerCase("appearanceChangesRethemeDiagramsWithoutRebuildingCanonicalText") { fixture ->
        val original = ThemeSettings(ReadingMode.ORIGINAL)
        val darkKeep = ThemeSettings(ReadingMode.ADAPTIVE, ImageTreatment.KEEP)
        val darkRecolor = darkKeep.copy(imageTreatment = ImageTreatment.RECOLOR)
        val sources = listOf("mermaid" to mermaid(), "dot" to
            "digraph Owned { a [label=\"Owned Alpha\",style=filled,fillcolor=\"#ff0000\"]; b [label=\"Owned Beta\",style=filled,fillcolor=\"#0066ff\"]; a -> b }")
        for ((index, input) in sources.withIndex()) {
            val caption = "Colors in the ${input.first} diagram"
            val flow = MarkdownDocument.parse("$caption\n\n```${input.first}\n${input.second}\n```")
            val rowSettings = NativeMarkdownDiagramRow::class.java.getDeclaredField("settings").apply { isAccessible = true }
            fun bindAppearance(settings: ThemeSettings, paper: Int, ink: Int) {
                fixture.bindAppearance(30L + index, flow, settings)
                fixture.await("mounted ${input.first} bitmap, paper and caption ink for $settings") {
                    val row = all(fixture.view).filterIsInstance<NativeMarkdownDiagramRow>().singleOrNull()
                    row != null && rowSettings.get(row) == settings && visibleBitmap(row) != null &&
                        (fixture.view.getBackground() as? ColorDrawable)?.color == paper &&
                        (row.selectionImage.getBackground() as? ColorDrawable)?.color == paper &&
                        visibleText(fixture.view).any { it.text.toString().trimEnd() == caption && it.currentTextColor == ink }
                }
            }
            val canonical = flow.plainText
            val diagram = flow.diagrams().single()
            bindAppearance(original, Color.WHITE, 0xff202124.toInt())
            fixture.assertColors(redBlue = true)
            val raw = fixture.imagePixels()
            assertEquals("Original diagrams retain their authored white paper", Color.WHITE, raw.first())
            var preparedChunks: Any? = null
            val chunksField = NativeReaderTextView::class.java.getDeclaredField("sourceChunks").apply { isAccessible = true }
            fixture.onMain { preparedChunks = chunksField.get(fixture.view) }
            val darkInk = 0xffeeeeee.toInt()
            bindAppearance(darkKeep, Color.BLACK, darkInk)
            assertArrayEquals("Dark keeps the authored diagram bitmap", raw, fixture.imagePixels())
            val notifications = AtomicInteger()
            val observer = object : RecyclerView.AdapterDataObserver() {
                override fun onChanged() { notifications.incrementAndGet() }
                override fun onItemRangeChanged(positionStart: Int, itemCount: Int) { notifications.incrementAndGet() }
            }
            fixture.onMain { fixture.view.adapter!!.registerAdapterDataObserver(observer) }
            try {
                bindAppearance(darkRecolor, Color.BLACK, darkInk)
                assertArrayEquals("Stored Recolor preserves the flattened diagram", raw, fixture.imagePixels())
                bindAppearance(darkKeep.copy(imageTreatment = ImageTreatment.DIM), Color.BLACK, darkInk)
                assertArrayEquals("Stored Dim preserves the flattened diagram", raw, fixture.imagePixels())
                fixture.onMain {
                    assertEquals("Image-only policy must not rebind the text adapter", 0, notifications.get())
                    assertSame("Appearance must reuse prepared canonical chunks", preparedChunks, chunksField.get(fixture.view))
                }
            } finally { fixture.cleanup { fixture.view.adapter!!.unregisterAdapterDataObserver(observer) } }
            bindAppearance(ThemeSettings(ReadingMode.INVERT), Color.BLACK, 0xffdfdedb.toInt())
            assertArrayEquals("Invert preserves every authored diagram pixel", raw, fixture.imagePixels())
            fixture.capture("${input.first}-inverted")
            bindAppearance(original, Color.WHITE, 0xff202124.toInt())
            assertArrayEquals("Returning to Original restores authored pixels", raw, fixture.imagePixels())
            fixture.onMain {
                assertSame(preparedChunks, chunksField.get(fixture.view))
                assertEquals(canonical, flow.plainText)
                assertEquals(diagram, flow.diagrams().single())
                assertTrue(button(fixture.view, "Show source").performClick())
            }
            fixture.await("unchanged canonical diagram source") {
                visibleText(fixture.view).any { it.text.toString() == diagram.source }
            }
            fixture.assertSourceGeometry()
            fixture.onMain { assertEquals(canonical.substring(diagram.start, diagram.end), diagram.source) }
        }
    }

    @Test fun appearanceReplacementRetiresQueuedPixelsAndKeepsLatestSettingsAndZoom() = readerCase("appearanceReplacementRetiresQueuedPixelsAndKeepsLatestSettingsAndZoom") { fixture ->
        lateinit var row: NativeMarkdownDiagramRow
        lateinit var retired: Job
        lateinit var current: Job
        val oldReady = AtomicInteger()
        val currentReady = AtomicInteger()
        val graphicWidth = AtomicReference<Float?>()
        val value = markdown("mermaid", mermaid()).diagrams().single()
        val jobField = NativeMarkdownDiagramRow::class.java.getDeclaredField("job").apply { isAccessible = true }
        fixture.onMain { activity ->
            fixture.root.removeView(fixture.view)
            row = NativeMarkdownDiagramRow(activity, fixture.scope, HorizontalScrollView(activity).apply { addView(TextView(activity)) }) { context, source, engine, signal ->
                DiagramRenderer.render(context, source, engine, signal).also { graphicWidth.set(it.width) }
            }
            fixture.root.addView(row, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        try {
            fixture.await("attached appearance row") { row.width > 0 && row.isAttachedToWindow }
            fixture.onMain {
                row.bind(40, value, false, false, 1f, Color.BLACK, Color.WHITE, true,
                    ThemeSettings(ReadingMode.ORIGINAL), {}, { oldReady.incrementAndGet() })
                retired = jobField.get(row) as Job
                assertTrue(visibleText(row).any { it.text.toString() == "Rendering diagram…" })
                row.bind(40, value, false, false, 1.5f, Color.WHITE, Color.BLACK, true,
                    ThemeSettings(ReadingMode.INVERT), {}, { currentReady.incrementAndGet() })
                current = jobField.get(row) as Job
            }
            fixture.await("current appearance and retired obsolete job") {
                retired.isCompleted && current.isCompleted && visibleBitmap(row) != null && currentReady.get() > 0
            }
            fixture.onMain {
                assertEquals("The obsolete appearance must not publish", 0, oldReady.get())
                assertEquals("Only the latest appearance may complete", 1, currentReady.get())
                assertEquals("The latest job uses Invert", Color.BLACK, requireNotNull(visibleBitmap(row)).getPixel(0, 0))
                val image = all(row).filterIsInstance<ImageView>().single()
                val available = row.width - row.context.readerDp(32)
                val normalWidth = minOf(available.toDouble(), requireNotNull(graphicWidth.get()).toDouble() *
                    row.resources.displayMetrics.density)
                val zoomedWidth = (normalWidth * 1.5).toInt()
                assertTrue("The expected latest zoom differs from the obsolete 1x size", zoomedWidth > normalWidth.toInt())
                assertEquals("The latest job owns the 1.5x measured display width", zoomedWidth, image.measuredWidth)
            }
            fixture.capture("latest-inverted-zoom", row)
        } finally { fixture.cleanup { row.release(); fixture.root.removeView(row) } }
    }

    @Test fun imageMeasurementKeepsTheDisplayPlaneBeyondRasterLimits() = readerCase("diagram-image-measurement") { fixture ->
        val diagram = markdown("mermaid", mermaid()).diagrams().single()
        data class ImageCase(val available: Int, val zoom: Float, val graphicWidth: Int,
            val graphicHeight: Int, val displayWidth: Int, val displayHeight: Int)
        var density = 0f
        fixture.onMain {
            density = fixture.root.resources.displayMetrics.density
            fixture.root.removeView(fixture.view)
        }
        val naturalWidth = 80.0 * density
        val compactWidth = naturalWidth.toInt().coerceAtLeast(1)
        val zoomedCompactWidth = (naturalWidth * 2).toInt().coerceAtLeast(1)
        val compactViewport = (naturalWidth * 4).toInt().coerceAtLeast(320)
        // An 80-unit graphic stays at its density-scaled natural width, even with spare
        // viewport space. Large graphics remain viewport-constrained before applying zoom.
        // The last case retains the existing one-pixel height rounding and raster cap.
        val cases = listOf(
            ImageCase(compactViewport, 1f, 80, 80, compactWidth, compactWidth),
            ImageCase(compactViewport, 2f, 80, 80, zoomedCompactWidth, zoomedCompactWidth),
            ImageCase(320, 1f, 4000, 2000, 320, 160),
            ImageCase(1800, 1f, 4000, 2000, 1800, 900),
            ImageCase(900, 2f, 4000, 2000, 1800, 900),
            ImageCase(1800, 1f, 4000, 1, 1800, 1),
        )
        for ((available, zoom, graphicWidth, graphicHeight, displayWidth, displayHeight) in cases) {
            val thin = graphicHeight == 1
            val ready = AtomicInteger()
            lateinit var row: NativeMarkdownDiagramRow
            fixture.onMain { activity ->
                row = NativeMarkdownDiagramRow(activity, fixture.scope,
                    HorizontalScrollView(activity).apply { addView(TextView(activity)) },
                ) { _, _, _, signal ->
                    signal.throwIfCanceled()
                    DiagramGraphic("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"$graphicWidth\" height=\"$graphicHeight\" " +
                        "viewBox=\"0 0 $graphicWidth $graphicHeight\" preserveAspectRatio=\"none\">" +
                        "<rect width=\"$graphicWidth\" height=\"$graphicHeight\" fill=\"#ff0000\"/>" +
                        "<rect x=\"${graphicWidth / 2}\" width=\"${graphicWidth / 2}\" height=\"$graphicHeight\" fill=\"#0000ff\"/></svg>",
                        graphicWidth.toFloat(), graphicHeight.toFloat())
                }
                fixture.root.addView(row, FrameLayout.LayoutParams(available + activity.readerDp(32),
                    FrameLayout.LayoutParams.WRAP_CONTENT))
            }
            try {
                fixture.await("mounted $available px diagram viewport") { row.width > 0 && row.isAttachedToWindow }
                fixture.onMain {
                    row.bind(93, diagram, false, false, zoom, Color.BLACK, Color.WHITE, true,
                        ThemeSettings(ReadingMode.ORIGINAL), {}, { ready.incrementAndGet() })
                }
                // visibleBitmap intentionally rejects mismatched image widths; using it here
                // would turn the old intrinsic-width failure into a readiness timeout.
                fixture.await("published drawable and settled $available px / $zoom x layout") {
                    ready.get() > 0 && settledHierarchy(row) &&
                        all(row).filterIsInstance<ImageView>().single().drawable is BitmapDrawable
                }
                fixture.onMain {
                    val image = all(row).filterIsInstance<ImageView>().single()
                    val viewport = image.parent as HorizontalScrollView
                    val drawable = image.drawable as BitmapDrawable
                    val bitmap = drawable.bitmap
                    assertEquals("The mounted viewport has the requested usable width", available,
                        viewport.width - viewport.paddingLeft - viewport.paddingRight)
                    assertEquals("Raster storage remains bounded independently of display width",
                        minOf(displayWidth, 1440), bitmap.width)
                    assertEquals("The supplied raster has distinct readable ends", Color.RED, bitmap.getPixel(0, bitmap.height / 2))
                    assertEquals(Color.BLUE, bitmap.getPixel(bitmap.width - 1, bitmap.height / 2))
                    assertEquals("Measurement must honor display width rather than bitmap intrinsic width", displayWidth, image.measuredWidth)
                    assertEquals(displayWidth, image.width)
                    assertTrue(viewport is NativeScrollIndicatorHorizontalScrollView)
                    assertTrue((viewport as NativeScrollIndicatorHorizontalScrollView).clipIndicatorContentToBottomPadding)
                    assertTrue(viewport.paddingBottom >= ReverbDesign.appearance.scrollIndicator
                        .horizontalContentGutterPx(viewport.resources.displayMetrics.density))
                    assertEquals(image.context.readerDp(4), viewport.paddingTop)
                    assertEquals(image.context.readerDp(16), viewport.paddingLeft)
                    assertEquals(image.context.readerDp(16), viewport.paddingRight)
                    assertTrue("The entire image plane is above the indicator clearance",
                        image.bottom <= viewport.height - viewport.paddingBottom)
                    assertEquals("The existing rounded display height is unchanged", displayHeight, image.measuredHeight)
                    assertEquals(displayHeight, image.height)
                    assertEquals(ImageView.ScaleType.FIT_CENTER, image.scaleType)
                    assertFalse("The measurement repair does not enable aspect-based remeasurement", image.adjustViewBounds)

                    // Drawable units may differ from bitmap pixels at the device's density.
                    // Check the actual matrix against the measured content plane, not LayoutParams.
                    val intrinsicWidth = drawable.intrinsicWidth.toFloat()
                    val intrinsicHeight = drawable.intrinsicHeight.toFloat()
                    assertTrue(intrinsicWidth > 0f && intrinsicHeight > 0f)
                    val mapped = RectF(0f, 0f, intrinsicWidth, intrinsicHeight)
                    image.imageMatrix.mapRect(mapped)
                    val contentWidth = (image.width - image.paddingLeft - image.paddingRight).toFloat()
                    val contentHeight = (image.height - image.paddingTop - image.paddingBottom).toFloat()
                    val scale = minOf(contentWidth / intrinsicWidth, contentHeight / intrinsicHeight)
                    val left = (contentWidth - intrinsicWidth * scale) * .5f
                    val top = (contentHeight - intrinsicHeight * scale) * .5f
                    assertEquals(left, mapped.left, .01f)
                    assertEquals(top, mapped.top, .01f)
                    assertEquals(left + intrinsicWidth * scale, mapped.right, .01f)
                    assertEquals(top + intrinsicHeight * scale, mapped.bottom, .01f)
                    if (!thin) {
                        // The supplied graphic should fill the display plane, with only drawable
                        // density rounding tolerated, not the old raster-sized central strip.
                        val rounding = 1f + 2f * scale
                        assertEquals(0f, mapped.top, rounding)
                        assertEquals(contentHeight, mapped.bottom, rounding)
                        assertEquals(contentWidth, mapped.width(), rounding)
                    } else {
                        assertEquals("Thin output keeps its one-pixel vertical plane", 1f, mapped.height(), .01f)
                    }
                    if (displayWidth > available) {
                        viewport.scrollTo(Int.MAX_VALUE, 0)
                        assertEquals("The zoomed display exposes its full horizontal range",
                            displayWidth - available, viewport.scrollX)
                        assertFalse("The diagram's end is reachable", viewport.canScrollHorizontally(1))
                        assertTrue("The zoomed diagram can return to its start", viewport.canScrollHorizontally(-1))
                        assertEquals("Mapped right-hand content reaches the viewport's trailing edge",
                            (viewport.width - viewport.paddingRight).toFloat(),
                            image.left - viewport.scrollX + image.paddingLeft + mapped.right, 1f + 2f * scale)
                        viewport.scrollTo(0, 0)
                        assertEquals(0, viewport.scrollX)
                        assertFalse(viewport.canScrollHorizontally(-1))
                    } else {
                        assertEquals("A natural-size graphic needs no horizontal scroll", 0, viewport.scrollX)
                        assertFalse(viewport.canScrollHorizontally(-1))
                        assertFalse(viewport.canScrollHorizontally(1))
                    }
                }
            } finally { fixture.cleanup { row.release(); fixture.root.removeView(row) } }
        }
    }

    @Test fun pendingDiagramProductionSurvivesWidthChangesAndUsesLatestGeometry() = readerCase("pending-diagram-width") { fixture ->
        val diagram = markdown("mermaid", mermaid()).diagrams().single()
        val jobField = NativeMarkdownDiagramRow::class.java.getDeclaredField("job").apply { isAccessible = true }
        val graphicField = NativeMarkdownDiagramRow::class.java.getDeclaredField("retainedGraphic").apply { isAccessible = true }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val signal = AtomicReference<CancellationSignal?>()
        val calls = AtomicInteger()
        val rasters = AtomicInteger()
        val ready = AtomicInteger()
        val publication = AtomicReference<Pair<Int, Int>?>()
        var pendingJob: Job? = null
        lateinit var row: NativeMarkdownDiagramRow
        fixture.onMain { activity ->
            fixture.root.removeView(fixture.view)
            row = NativeMarkdownDiagramRow(activity, fixture.scope, HorizontalScrollView(activity).apply { addView(TextView(activity)) }) { _, text, engine, request ->
                check(Looper.myLooper() != Looper.getMainLooper())
                check(text == diagram.source && engine == diagram.engine)
                calls.incrementAndGet(); signal.set(request); entered.countDown()
                release.await()
                request.throwIfCanceled()
                DiagramGraphic("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"4096\" height=\"4096\"><rect width=\"4096\" height=\"4096\" fill=\"#ff0000\"/></svg>", 4096f, 4096f,
                    onRasterReady = { rasters.incrementAndGet() })
            }
            fixture.root.addView(row, FrameLayout.LayoutParams(640, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        try {
            fixture.await("attached bounded production row") { row.width == 640 && row.isAttachedToWindow }
            fixture.onMain {
                assertTrue(448 > row.context.readerDp(32))
                row.bind(91, diagram, false, false, 1f, Color.BLACK, Color.WHITE, true,
                    ThemeSettings(ReadingMode.ORIGINAL), {}, {
                        val image = all(row).filterIsInstance<ImageView>().single()
                        publication.set(image.layoutParams.width to ((image.drawable as? BitmapDrawable)?.bitmap?.width ?: -1))
                        ready.incrementAndGet()
                    })
                pendingJob = jobField.get(row) as Job
            }
            fixture.await("SVG producer entered before resize") { entered.count == 0L }
            fixture.assertCompactDiagramLoading(row)
            for (width in listOf(512, 448)) {
                fixture.onMain { row.layoutParams = row.layoutParams.apply { this.width = width } }
                fixture.await("pending producer sees width $width") { row.width == width }
                fixture.onMain {
                    assertEquals("Geometry must not start another SVG producer", 1, calls.get())
                    assertFalse("Width alone must not cancel SVG production", requireNotNull(signal.get()).isCanceled)
                    assertSame(pendingJob, jobField.get(row))
                    assertFalse(requireNotNull(pendingJob).isCancelled)
                    assertEquals(0, ready.get())
                }
            }
            fixture.onMain { row.layoutParams = row.layoutParams.apply { width = 0 } }
            fixture.await("zero width while SVG production remains pending") { row.width == 0 }
            fixture.onMain {
                assertFalse(requireNotNull(signal.get()).isCanceled)
                assertSame(pendingJob, jobField.get(row))
            }
            release.countDown()
            fixture.await("bounded SVG waits for a positive viewport") {
                requireNotNull(pendingJob).isCompleted && jobField.get(row) == null && graphicField.get(row) != null
            }
            fixture.onMain {
                assertEquals(1, calls.get()); assertEquals(0, ready.get())
                assertEquals("A zero viewport must not complete a raster", 0, rasters.get())
                assertNull(all(row).filterIsInstance<ImageView>().single().drawable)
                row.layoutParams = row.layoutParams.apply { width = 448 }
            }
            fixture.await("latest width accepted from the original producer") {
                requireNotNull(pendingJob).isCompleted && jobField.get(row) == null && visibleBitmap(row) != null
            }
            fixture.onMain {
                val available = row.width - row.context.readerDp(32)
                assertEquals(1, calls.get()); assertEquals(1, ready.get())
                assertEquals(1, rasters.get())
                assertEquals(available to available, publication.get())
                val bitmap = requireNotNull(visibleBitmap(row))
                assertEquals(available, bitmap.width)
                assertEquals(Color.RED, bitmap.getPixel(bitmap.width / 2, bitmap.height / 2))
            }
        } finally {
            release.countDown()
            runBlocking { pendingJob?.join() }
            fixture.cleanup { row.release(); fixture.root.removeView(row) }
        }
    }

    @Test fun configurationChangesRejectPendingRasterAndKeepCurrentOwnerRecoverable() = readerCase("raster-configuration-currentness") { fixture ->
        val original = markdown("mermaid", mermaid()).diagrams().single()
        val replacement = markdown("mermaid", mermaid(alternate = true)).diagrams().single()
        fixture.onMain { fixture.root.removeView(fixture.view) }
        for (boundary in listOf("current", "inactive", "new owner")) {
            val producerEntered = CountDownLatch(1)
            val releaseProducer = CountDownLatch(1)
            val rasterReady = CountDownLatch(1)
            val releaseRaster = CountDownLatch(1)
            val productionSignal = AtomicReference<CancellationSignal?>()
            val rasterSignal = AtomicReference<CancellationSignal?>()
            val calls = AtomicInteger()
            val draws = AtomicInteger()
            val drawFailure = AtomicReference<String?>()
            val publications = ArrayList<Pair<Long, Int>>()
            lateinit var row: NativeMarkdownDiagramRow
            lateinit var owned: android.content.res.Resources
            lateinit var originalConfiguration: android.content.res.Configuration
            lateinit var originalMetrics: android.util.DisplayMetrics
            lateinit var globals: List<Triple<android.content.res.Resources, android.content.res.Configuration, android.util.DisplayMetrics>>
            lateinit var tree: ViewTreeObserver
            var pendingJob: Job? = null
            var retiredJobs = emptyList<Job>()
            val draw = ViewTreeObserver.OnDrawListener {
                val image = all(row).filterIsInstance<ImageView>().single()
                val bitmap = (image.drawable as? BitmapDrawable)?.bitmap
                if (bitmap != null && image.getGlobalVisibleRect(Rect())) {
                    if (bitmap.width != 506 || image.width != 506 || all(row).filterIsInstance<TextView>().any {
                        it.isShown && it.text.toString() == "Rendering diagram…"
                    }) drawFailure.compareAndSet(null, "An obsolete raster or loading geometry reached drawing")
                    draws.incrementAndGet()
                }
            }
            fun configure(density: Int) {
                val config = android.content.res.Configuration(owned.configuration).apply { densityDpi = density }
                val metrics = android.util.DisplayMetrics().apply {
                    setTo(owned.displayMetrics)
                    densityDpi = density
                    this.density = density / 160f
                }
                // Deprecated process-wide use is avoided: isolation is asserted below,
                // copies are supplied, and the owned resource snapshot is restored in finally.
                owned.updateConfiguration(config, metrics)
                assertEquals(density, row.resources.configuration.densityDpi)
                assertEquals(32, row.context.readerDp(32))
                assertEquals(640, row.width)
            }
            fun bind(key: Long, diagram: app.smallthingz.alldoc.core.MarkdownDiagram) {
                row.bind(key, diagram, false, false, 1f, Color.BLACK, Color.WHITE, true,
                    ThemeSettings(ReadingMode.ORIGINAL), {}, {
                        val image = all(row).filterIsInstance<ImageView>().single()
                        publications += key to (image.drawable as BitmapDrawable).bitmap.width
                    })
            }
            fixture.onMain { activity ->
                globals = listOf(activity.resources, activity.applicationContext.resources).map { resources ->
                    Triple(resources, android.content.res.Configuration(resources.configuration),
                        android.util.DisplayMetrics().apply { setTo(resources.displayMetrics) })
                }
                owned = activity.createConfigurationContext(
                    android.content.res.Configuration(activity.resources.configuration).apply { densityDpi = 160 }).resources
                globals.forEach { (resources, _, _) ->
                    assertNotSame("Never update Activity/application resources", resources, owned)
                    assertNotSame(resources.configuration, owned.configuration)
                    assertNotSame(resources.displayMetrics, owned.displayMetrics)
                    assertNotSame("Configuration updates also affect Assets; they must be isolated", resources.assets, owned.assets)
                }
                originalConfiguration = android.content.res.Configuration(owned.configuration)
                originalMetrics = android.util.DisplayMetrics().apply { setTo(owned.displayMetrics) }
                val context = object : android.content.ContextWrapper(activity) {
                    override fun getResources(): android.content.res.Resources = owned
                }
                row = NativeMarkdownDiagramRow(context, fixture.scope, HorizontalScrollView(context).apply { addView(TextView(context)) }) { _, text, _, signal ->
                    val first = calls.incrementAndGet() == 1
                    if (first) {
                        productionSignal.set(signal)
                        producerEntered.countDown()
                        releaseProducer.await()
                    }
                    signal.throwIfCanceled()
                    val color = if (text == original.source) "#ff0000" else "#0000ff"
                    DiagramGraphic("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"500\" height=\"100\"><rect width=\"500\" height=\"100\" fill=\"$color\"/></svg>",
                        500f, 100f, onRasterReady = if (first) { signalAtRaster ->
                            rasterSignal.set(signalAtRaster)
                            rasterReady.countDown()
                            releaseRaster.await()
                        } else null)
                }
                fixture.root.addView(row, FrameLayout.LayoutParams(640, FrameLayout.LayoutParams.WRAP_CONTENT))
                tree = row.viewTreeObserver
                tree.addOnDrawListener(draw)
            }
            try {
                fixture.await("attached isolated configuration row") { row.width == 640 && row.isAttachedToWindow }
                fixture.onMain {
                    assertEquals(160, row.resources.configuration.densityDpi)
                    assertEquals(32, row.context.readerDp(32))
                    bind(96, original)
                    // The controlled producer keeps the real child job alive; no private Row field is read.
                    pendingJob = requireNotNull(fixture.scope.coroutineContext[Job]).children.single()
                }
                fixture.await("controlled SVG producer entered") { producerEntered.count == 0L }
                fixture.onMain { configure(161); assertTrue(publications.isEmpty()) }
                releaseProducer.countDown()
                fixture.await("first real 503px raster is held before acceptance") { rasterReady.count == 0L }
                fixture.onMain {
                    assertEquals(503, (500f * owned.displayMetrics.density).toInt())
                    configure(162)
                    assertEquals(506, (500f * owned.displayMetrics.density).toInt())
                    assertFalse(requireNotNull(rasterSignal.get()).isCanceled)
                    assertFalse(requireNotNull(productionSignal.get()).isCanceled)
                    assertTrue(publications.isEmpty())
                    when (boundary) {
                        "inactive" -> row.setActive(false)
                        "new owner" -> bind(97, replacement)
                    }
                }
                releaseRaster.countDown()
                fixture.await("original raster attempt retires or completes") { requireNotNull(pendingJob).isCompleted }
                if (boundary == "inactive") fixture.onMain {
                    assertTrue(requireNotNull(productionSignal.get()).isCanceled)
                    assertTrue(publications.isEmpty())
                    assertNull(all(row).filterIsInstance<ImageView>().single().drawable)
                    assertEquals(1, calls.get())
                    row.setActive(true)
                }
                fixture.await("current configuration is accepted and actually drawn") {
                    visibleBitmap(row) != null && settledHierarchy(row) && draws.get() > 0
                }
                fixture.onMain {
                    val key = if (boundary == "new owner") 97L else 96L
                    assertEquals("No stale owner/configuration may publish", listOf(key to 506), publications)
                    assertNull(drawFailure.get())
                    assertEquals(if (boundary == "current") 1 else 2, calls.get())
                    val accepted = requireNotNull(visibleBitmap(row))
                    assertEquals(if (boundary == "new owner") Color.BLUE else Color.RED,
                        accepted.getPixel(accepted.width / 2, accepted.height / 2))
                    bind(key, if (boundary == "new owner") replacement else original)
                    row.setActive(false, retainCompletedPresentation = true)
                    assertSame("Accepted configuration must remain eligible for same-state pause", accepted,
                        (all(row).filterIsInstance<ImageView>().single().drawable as BitmapDrawable).bitmap)
                    row.setActive(true)
                    assertSame(accepted, requireNotNull(visibleBitmap(row)))
                    assertEquals(1, publications.size)
                    assertEquals(if (boundary == "current") 1 else 2, calls.get())
                }
            } finally {
                releaseProducer.countDown(); releaseRaster.countDown()
                fixture.cleanup {
                    if (tree.isAlive) tree.removeOnDrawListener(draw)
                    retiredJobs = requireNotNull(fixture.scope.coroutineContext[Job]).children.toList()
                    row.release(); fixture.root.removeView(row)
                }
                runBlocking { retiredJobs.forEach { it.join() } }
                fixture.cleanup {
                    owned.updateConfiguration(originalConfiguration, originalMetrics)
                    globals.forEach { (resources, config, metrics) ->
                        assertEquals("Global configuration stayed untouched", config, resources.configuration)
                        assertEquals("Global display metrics stayed untouched", metrics, resources.displayMetrics)
                    }
                }
            }
        }
    }

    @Test fun widthChangeAfterRasterRejectsOldGeometryWithoutRepeatingSvgProduction() = readerCase("raster-ready-width") { fixture ->
        val diagram = markdown("mermaid", mermaid()).diagrams().single()
        val jobField = NativeMarkdownDiagramRow::class.java.getDeclaredField("job").apply { isAccessible = true }
        val rasterReady = CountDownLatch(1)
        val releaseRaster = CountDownLatch(1)
        val replacementEntered = CountDownLatch(1)
        val releaseReplacement = CountDownLatch(1)
        val productionSignal = AtomicReference<CancellationSignal?>()
        val rasterSignal = AtomicReference<CancellationSignal?>()
        val rasterReturned = AtomicBoolean()
        val calls = AtomicInteger()
        val ready = AtomicInteger()
        val publication = AtomicReference<Pair<Int, Int>?>()
        var pendingJob: Job? = null
        var replacementJob: Job? = null
        lateinit var row: NativeMarkdownDiagramRow
        fixture.onMain { activity ->
            fixture.root.removeView(fixture.view)
            row = NativeMarkdownDiagramRow(activity, fixture.scope, HorizontalScrollView(activity).apply { addView(TextView(activity)) }) { _, _, _, signal ->
                check(Looper.myLooper() != Looper.getMainLooper())
                val call = calls.incrementAndGet()
                productionSignal.set(signal)
                if (call == 2) {
                    replacementEntered.countDown()
                    releaseReplacement.await()
                    signal.throwIfCanceled()
                }
                DiagramGraphic("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"4096\" height=\"4096\"><rect width=\"4096\" height=\"4096\" fill=\"#ff0000\"/></svg>", 4096f, 4096f,
                    onRasterReady = { projectionSignal ->
                        // This existing hook runs after a real raster, before Row can accept it.
                        rasterSignal.set(projectionSignal); rasterReady.countDown()
                        releaseRaster.await()
                        rasterReturned.set(true)
                    })
            }
            fixture.root.addView(row, FrameLayout.LayoutParams(640, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        try {
            fixture.await("attached bounded raster row") { row.width == 640 && row.isAttachedToWindow }
            fixture.onMain {
                assertTrue(448 > row.context.readerDp(32))
                row.bind(92, diagram, false, false, 1f, Color.BLACK, Color.WHITE, true,
                    ThemeSettings(ReadingMode.ORIGINAL), {}, {
                        val image = all(row).filterIsInstance<ImageView>().single()
                        publication.set(image.layoutParams.width to ((image.drawable as? BitmapDrawable)?.bitmap?.width ?: -1))
                        ready.incrementAndGet()
                    })
                pendingJob = jobField.get(row) as Job
            }
            fixture.await("old-width raster exists before acceptance") { rasterReady.count == 0L }
            fixture.onMain {
                assertEquals(0, ready.get())
                assertNull(visibleBitmap(row))
                row.layoutParams = row.layoutParams.apply { width = 448 }
            }
            fixture.await("new geometry while old raster is held") { row.width == 448 }
            fixture.onMain {
                assertTrue("Obsolete raster cancellation is independent", requireNotNull(rasterSignal.get()).isCanceled)
                assertFalse("Width does not retire completed SVG ownership", requireNotNull(productionSignal.get()).isCanceled)
                assertFalse(requireNotNull(pendingJob).isCancelled)
                assertSame(pendingJob, jobField.get(row))
                assertEquals(1, calls.get()); assertEquals(0, ready.get())
            }
            releaseRaster.countDown()
            fixture.await("only current raster is published") {
                rasterReturned.get() && requireNotNull(pendingJob).isCompleted && jobField.get(row) == null && visibleBitmap(row) != null
            }
            fixture.onMain {
                val available = row.width - row.context.readerDp(32)
                assertEquals("A stale raster must not cause another engine call", 1, calls.get())
                assertEquals("Only accepted geometry publishes completion", 1, ready.get())
                assertEquals(available to available, publication.get())
                val bitmap = requireNotNull(visibleBitmap(row))
                assertEquals(available, bitmap.width)
                assertEquals(Color.RED, bitmap.getPixel(bitmap.width / 2, bitmap.height / 2))
            }
            fixture.await("accepted raster layout settled") { settledHierarchy(row) }
            fixture.onMain {
                val replacement = markdown("mermaid", mermaid(alternate = true)).diagrams().single()
                row.bind(92, replacement, false, false, 1f, Color.BLACK, Color.WHITE, true,
                    ThemeSettings(ReadingMode.ORIGINAL), {}, {
                        val currentImage = all(row).filterIsInstance<ImageView>().single()
                        publication.set(currentImage.layoutParams.width to ((currentImage.drawable as? BitmapDrawable)?.bitmap?.width ?: -1))
                        ready.incrementAndGet()
                    })
                replacementJob = jobField.get(row) as Job
            }
            fixture.await("changed source waits in its own producer") { replacementEntered.count == 0L }
            fixture.assertCompactDiagramLoading(row)
            releaseReplacement.countDown()
            fixture.await("changed source publishes its own geometry") {
                requireNotNull(replacementJob).isCompleted && jobField.get(row) == null && visibleBitmap(row) != null
            }
            fixture.onMain {
                val available = row.width - row.context.readerDp(32)
                assertEquals("Only the changed source starts another SVG producer", 2, calls.get())
                assertEquals("Each accepted source publishes once", 2, ready.get())
                assertEquals(available to available, publication.get())
                assertEquals(available, requireNotNull(visibleBitmap(row)).width)
            }
        } finally {
            releaseRaster.countDown()
            releaseReplacement.countDown()
            runBlocking { pendingJob?.join(); replacementJob?.join() }
            fixture.cleanup { row.release(); fixture.root.removeView(row) }
        }
    }

    @Test fun sourceChangeAndDetachStillCancelPendingDiagramProduction() = readerCase("pending-diagram-owner-retirement") { fixture ->
        val original = markdown("mermaid", mermaid()).diagrams().single()
        val replacement = markdown("mermaid", mermaid(alternate = true)).diagrams().single()
        val jobField = NativeMarkdownDiagramRow::class.java.getDeclaredField("job").apply { isAccessible = true }
        val graphicField = NativeMarkdownDiagramRow::class.java.getDeclaredField("retainedGraphic").apply { isAccessible = true }
        fixture.onMain { fixture.root.removeView(fixture.view) }
        for (boundary in listOf("source", "detach", "completed pause")) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val signal = AtomicReference<CancellationSignal?>()
            val obsoleteGraphic = AtomicReference<DiagramGraphic?>()
            val returned = AtomicBoolean()
            val calls = AtomicInteger()
            val oldReady = AtomicInteger()
            val freshReady = AtomicInteger()
            val oldFontReleases = AtomicInteger()
            val freshFontReleases = AtomicInteger()
            fun capturedFonts(first: Boolean): DiagramTypefaceResolver {
                val directory = File(fixture.root.context.cacheDir, "owned-unread-late-diagram-fonts")
                val sha = "b".repeat(64)
                val face = ManagedFontFace(File(directory, "unused.ttf"), sha,
                    FontFaceMetadata("Owned baseline", "Regular", 400, false, 0))
                return DocumentFontSnapshot("a".repeat(64), directory, File(directory, "manifest"), listOf(face), {
                    (if (first) oldFontReleases else freshFontReleases).incrementAndGet()
                }).use { snapshot ->
                    DiagramFontPlan.capture(snapshot, DiagramFontPolicy(listOf(face.metadata.family)),
                        mapOf(sha to setOf(DiagramFontOrigin.BUNDLED))).use { plan ->
                        // Empty aliases exercise real lease ownership without loading fake font bytes.
                        DiagramTypefaceResolver.create(plan, emptySet()) {}
                    }
                }
            }
            var pendingJob: Job? = null
            lateinit var row: NativeMarkdownDiagramRow
            fixture.onMain { activity ->
                row = NativeMarkdownDiagramRow(activity, fixture.scope, HorizontalScrollView(activity).apply { addView(TextView(activity)) }) { _, text, _, request ->
                    check(Looper.myLooper() != Looper.getMainLooper())
                    val first = calls.incrementAndGet() == 1
                    if (first) {
                        check(text == original.source)
                        signal.set(request); entered.countDown(); release.await()
                    } else {
                        check(text == if (boundary == "source") replacement.source else original.source)
                        request.throwIfCanceled()
                    }
                    val color = if (first) "#ff0000" else "#0000ff"
                    val graphic = DiagramGraphic("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"16\" height=\"16\"><rect width=\"16\" height=\"16\" fill=\"$color\"/></svg>", 16f, 16f, fonts = capturedFonts(first))
                    // Deliberately return an actual old graphic after cancellation.
                    if (first) { obsoleteGraphic.set(graphic); returned.set(true) }
                    graphic
                }
                fixture.root.addView(row, FrameLayout.LayoutParams(640, FrameLayout.LayoutParams.WRAP_CONTENT))
            }
            try {
                fixture.await("attached $boundary retirement row") { row.width == 640 && row.isAttachedToWindow }
                fixture.onMain {
                    row.bind(93, original, false, false, 1f, Color.BLACK, Color.WHITE, true,
                        ThemeSettings(ReadingMode.ORIGINAL), {}, { oldReady.incrementAndGet() })
                    pendingJob = jobField.get(row) as Job
                }
                fixture.await("$boundary producer entered") { entered.count == 0L }
                fixture.onMain {
                    if (boundary == "source") row.bind(93, replacement, false, false, 1f, Color.BLACK, Color.WHITE, true,
                        ThemeSettings(ReadingMode.ORIGINAL), {}, { freshReady.incrementAndGet() })
                    else if (boundary == "completed pause") row.setActive(false, retainCompletedPresentation = true)
                    else fixture.root.removeView(row)
                    assertTrue("$boundary must cancel real SVG production", requireNotNull(signal.get()).isCanceled)
                    assertTrue(requireNotNull(pendingJob).isCancelled)
                }
                release.countDown()
                runBlocking { requireNotNull(pendingJob).join() }
                fixture.onMain {
                    assertTrue("The retired producer really returned", returned.get())
                    assertNotNull(obsoleteGraphic.get())
                    assertEquals("A cancelled producer's late graphic releases its font lease", 1, oldFontReleases.get())
                    assertEquals("The replacement lease is not owned by the retired job", 0, freshFontReleases.get())
                    assertNotSame("A retired graphic cannot be retained", obsoleteGraphic.get(), graphicField.get(row))
                    assertEquals("The old owner cannot publish completion", 0, oldReady.get())
                    if (boundary != "source") {
                        assertEquals(boundary == "completed pause", row.isAttachedToWindow)
                        assertNull(visibleBitmap(row)); assertNull(graphicField.get(row))
                        assertEquals(1, calls.get()); assertEquals(0, freshReady.get())
                        row.bind(93, original, false, false, 1f, Color.BLACK, Color.WHITE, true,
                            ThemeSettings(ReadingMode.ORIGINAL), {}, { freshReady.incrementAndGet() })
                        if (boundary == "detach") fixture.root.addView(row, FrameLayout.LayoutParams(640, FrameLayout.LayoutParams.WRAP_CONTENT))
                    }
                }
                fixture.await("$boundary recovers with a fresh owner result") { jobField.get(row) == null && visibleBitmap(row) != null }
                fixture.onMain {
                    assertEquals(2, calls.get()); assertEquals(1, freshReady.get()); assertEquals(0, oldReady.get())
                    val bitmap = requireNotNull(visibleBitmap(row))
                    assertEquals(Color.BLUE, bitmap.getPixel(bitmap.width / 2, bitmap.height / 2))
                    assertNotSame(obsoleteGraphic.get(), graphicField.get(row))
                    assertEquals("The displayed row retains its captured fonts", 0, freshFontReleases.get())
                    row.release()
                    assertEquals("Retiring the field releases the replacement lease once", 1, freshFontReleases.get())
                    assertEquals(1, oldFontReleases.get())
                }
            } finally {
                release.countDown()
                runBlocking { pendingJob?.join() }
                fixture.cleanup { row.release(); fixture.root.removeView(row) }
            }
        }
    }

    private fun mermaid(alternate: Boolean = false): String = """
        flowchart LR
          a["Owned Alpha"] --> b["Owned Beta"]
          style a fill:${if (alternate) "#00aa00" else "#ff0000"},stroke:#111111,color:#111111
          style b fill:${if (alternate) "#aa00aa" else "#0066ff"},stroke:#111111,color:#111111
    """.trimIndent() + "\n%% Owned trailing spaces   "

    private fun markdown(language: String, source: String) = MarkdownDocument.parse("```$language\n$source\n```")

    private fun readerCase(name: String, block: (Fixture) -> Unit) {
        val supplied = InstrumentationRegistry.getArguments().getString("alldocDeadlineElapsedMs")?.let {
            requireNotNull(it.toLongOrNull()) { "alldocDeadlineElapsedMs must be an elapsed-time deadline" }
        }
        val deadline = supplied ?: Long.MAX_VALUE
        check(deadline > SystemClock.elapsedRealtime()) { "The supplied reader deadline has expired" }
        val captures = Captures.create(name)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var successful = false
        try {
            launchReaderTestActivity().use { scenario ->
                val fixture = Fixture(scenario, scope, deadline, captures)
                try { fixture.mount(); block(fixture) }
                finally { fixture.dispose() }
            }
            assertTrue("This case exceeded its shared elapsed-time deadline", SystemClock.elapsedRealtime() < deadline)
            successful = true
        } finally {
            scope.cancel()
            captures?.finish(successful)
        }
    }

    private class Fixture(val scenario: ActivityScenario<ReaderTestActivity>, val scope: CoroutineScope,
        private val deadline: Long, private val captures: Captures?) {
        lateinit var view: NativeReaderTextView
        lateinit var root: FrameLayout
        val chromeTaps = AtomicInteger()
        var results: Triple<Long, Int, Int>? = null
        var searchResultCount = 0
        fun onMain(block: (ReaderTestActivity) -> Unit) {
            checkDeadline()
            scenario.onActivity { block(it) }
            checkDeadline()
        }
        fun cleanup(block: (ReaderTestActivity) -> Unit) { scenario.onActivity { block(it) } }
        fun dispose() = cleanup {
            if (::view.isInitialized) view.dispose()
            if (::root.isInitialized) root.removeAllViews()
        }
        private fun checkDeadline() = assertTrue("This case exceeded its shared elapsed-time deadline", SystemClock.elapsedRealtime() < deadline)
        fun mount() = onMain { activity ->
            root = FrameLayout(activity)
            view = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks(
                onPosition = { _, _ -> }, onScrollEnd = {}, onLink = { _, _ -> },
                onSearchResult = { key, current, total ->
                    results = Triple(key, current, total)
                    searchResultCount++
                },
                onTap = { chromeTaps.incrementAndGet() },
            ))
            root.addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            activity.setContentView(root)
        }
        fun bind(key: Long, document: MarkdownDocument) = onMain {
            view.bind(NativeReaderTextState(key, document.plainText, document, false, TextPosition(), Color.BLACK, Color.WHITE, "", true,
                ThemeSettings(ReadingMode.ORIGINAL)))
        }
        fun bindAppearance(key: Long, document: MarkdownDocument, settings: ThemeSettings) = onMain {
            val palette = DocumentColors.palette(settings)
            view.bind(NativeReaderTextState(key, document.plainText, document, false, TextPosition(),
                palette.foreground, palette.background, "", true, settings))
        }
        fun imagePixels(target: View = view): IntArray {
            var pixels = IntArray(0)
            onMain {
                val bitmap = requireNotNull(visibleBitmap(target))
                pixels = IntArray(bitmap.width * bitmap.height)
                bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            }
            return pixels
        }
        fun await(label: String, condition: () -> Boolean) {
            val conditionDeadline = min(SystemClock.elapsedRealtime() + 20_000L, deadline)
            while (true) {
                assertTrue("Timed out waiting for $label", SystemClock.elapsedRealtime() < conditionDeadline)
                var ready = false
                onMain { ready = condition() }
                assertTrue("Timed out waiting for $label", SystemClock.elapsedRealtime() < conditionDeadline)
                if (ready) return
                SystemClock.sleep(20)
            }
        }
        fun awaitImage() {
            await("an actual diagram bitmap") { visibleBitmap(view) != null }
            awaitStableLayout(view)
        }
        fun awaitError() {
            await("an explicit diagram error") { visibleText(view).any { it.text.toString().startsWith("Diagram could not be rendered.") } }
            awaitStableLayout(view)
        }
        fun assertCompactDiagramLoading(row: NativeMarkdownDiagramRow) {
            awaitStableLayout(row)
            onMain {
                val status = visibleText(row).single { it.text.toString() == "Rendering diagram…" }
                val source = button(row, "Show source")
                assertTrue("Pending status remains fully visible", fullyVisible(status))
                assertCompleteText(status, "pending diagram status")
                assertEquals(status.text.toString(), status.createAccessibilityNodeInfo().text.toString())
                assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, status.accessibilityLiveRegion)
                assertTrue("Source stays enabled and fully visible while rendering", source.isEnabled && fullyVisible(source))
                assertTrue("Source retains its own target", source.width >= source.context.readerDp(48) && source.height >= source.context.readerDp(48))
                assertEquals("Unknown geometry adds no blank image reservation after status",
                    bounds(status).bottom + row.paddingBottom, bounds(row).bottom)
            }
        }
        private fun awaitStableLayout(target: View) {
            val ready = AtomicBoolean()
            lateinit var observer: ViewTreeObserver
            lateinit var listener: ViewTreeObserver.OnPreDrawListener
            onMain {
                var previous: List<Int>? = null
                observer = target.viewTreeObserver
                listener = ViewTreeObserver.OnPreDrawListener {
                    val current = if (settledHierarchy(target)) layoutSnapshot(target) else null
                    ready.set(current != null && previous == current)
                    previous = current
                    if (!ready.get()) target.postInvalidateOnAnimation()
                    true
                }
                observer.addOnPreDrawListener(listener)
                target.postInvalidateOnAnimation()
            }
            try { await("two settled diagram pre-draw frames") { ready.get() && settledHierarchy(target) } }
            catch (failure: Throwable) {
                try { captures?.recordUnsettled(scenario, target, failure.message.orEmpty()) }
                catch (recordFailure: Throwable) { failure.addSuppressed(recordFailure) }
                throw failure
            }
            finally { cleanup {
                if (observer.isAlive) observer.removeOnPreDrawListener(listener)
                else target.viewTreeObserver.takeIf { it.isAlive }?.removeOnPreDrawListener(listener)
            } }
        }
        fun assertDiagramHeader(target: View = view) = onMain {
            val row = if (target is NativeMarkdownDiagramRow) target else all(target).filterIsInstance<NativeMarkdownDiagramRow>().single()
            val viewport = if (target === row) requireNotNull(row.parent as? View) else target
            val viewportBounds = bounds(viewport)
            assertEquals("The diagram row fills the reader's content width", viewport.width - viewport.paddingLeft - viewport.paddingRight, row.width)
            assertEquals("The diagram row starts at the reader's content edge", viewportBounds.left + viewport.paddingLeft, bounds(row).left)
            val title = all(row).filterIsInstance<TextView>().single { it.text.toString() in setOf("Mermaid", "Graphviz") }
            assertEquals("The compact engine label retains its full accessible name", "${title.text} diagram", title.contentDescription.toString())
            assertTrue("The diagram title must be fully visible", fullyVisible(title))
            assertCompleteText(title, "diagram title")
            val toggle = all(row).filterIsInstance<NativeMaterialButtonView>().single {
                it.isShown && it.contentDescription.toString() in setOf(
                    "Show source", "Show diagram", "Diagram source is shown for search results")
            }
            if (toggle.contentDescription.toString() == "Diagram source is shown for search results") {
                assertFalse("Search owns the source mode", row.showsImage)
                assertFalse("Search-forced source cannot be toggled", toggle.isEnabled)
            } else assertEquals(if (row.showsImage) "Show source" else "Show diagram", toggle.contentDescription.toString())
            assertEquals(if (row.showsImage) "Source" else "Diagram", toggle.label.getText())
            val header = requireNotNull(title.parent as? ViewGroup)
            assertSame("The source control shares the compact header", header, toggle.parent)
            val headerItems = listOf(title) + all(header).filterIsInstance<NativeMaterialButtonView>().filter { it.isShown }
            for (item in headerItems) {
                assertTrue("Wrapped header items remain inside the header", bounds(header).contains(bounds(item)))
                assertTrue("Wrapped header items remain fully visible", fullyVisible(item))
                assertCompleteText(item, "diagram header item")
                if (item is NativeMaterialButtonView) {
                    assertTrue("Header controls retain 48dp targets", item.width >= item.context.readerDp(48) && item.height >= item.context.readerDp(48))
                    assertEquals("Compact controls retain full action tooltips", item.contentDescription.toString(), item.tooltipText?.toString())
                    when (item.contentDescription.toString()) {
                        "Show diagram description" -> assertEquals("Description", item.label.getText())
                        "Hide diagram description" -> assertEquals("Hide description", item.label.getText())
                        "Show diagram error details" -> assertEquals("Details", item.label.getText())
                        "Hide diagram error details" -> assertEquals("Hide details", item.label.getText())
                    }
                }
            }
            for (index in headerItems.indices) for (other in index + 1 until headerItems.size) {
                assertFalse("Wrapping cannot overlap header items", Rect.intersects(bounds(headerItems[index]), bounds(headerItems[other])))
            }
            assertTrue("The header is settled", settledHierarchy(row))
        }
        fun assertErrorGeometry(retryExpected: Boolean) {
            awaitStableLayout(view)
            assertDiagramHeader()
            onMain {
                val row = all(view).filterIsInstance<NativeMarkdownDiagramRow>().single()
                val error = all(row).filterIsInstance<TextView>().single { it.text.toString().startsWith("Diagram could not be rendered.") }
                assertEquals("Error status uses the full row width", row.width - row.paddingLeft - row.paddingRight, error.width)
                assertEquals("The status remains concise without dropping the diagnostic", "Diagram could not be rendered.", error.text.toString())
                assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, error.accessibilityLiveRegion)
                assertTrue("The owned parse error must remain readable in the viewport", fullyVisible(error))
                assertCompleteText(error, "diagram error status")
                val control = all(row).filterIsInstance<NativeMaterialButtonView>().single { it.isShown && it.contentDescription.toString() in setOf("Show diagram error details", "Hide diagram error details") }
                assertFailureDetails(row, failureMessage(row), ViewCompat.getStateDescription(control)?.toString() == "Expanded")
                val retry = all(row).filterIsInstance<NativeMaterialButtonView>().single { it.label.getText() == "Retry diagram" }
                if (retryExpected) {
                    assertTrue("Retry must be fully visible", fullyVisible(retry))
                    assertTrue("Retry retains a 48dp target", retry.width >= retry.context.readerDp(48) && retry.height >= retry.context.readerDp(48))
                    assertTrue("Retry follows the concise status", bounds(retry).top >= bounds(error).bottom)
                } else assertEquals(View.GONE, retry.visibility)
            }
        }
        fun assertDetails(expected: String, expanded: Boolean, target: View = view) {
            awaitStableLayout(target)
            onMain {
                val row = if (target is NativeMarkdownDiagramRow) target else all(target).filterIsInstance<NativeMarkdownDiagramRow>().single()
                assertFailureDetails(row, expected, expanded)
            }
        }
        fun assertSourceGeometry() {
            awaitStableLayout(view)
            assertDiagramHeader()
            onMain {
                val row = all(view).filterIsInstance<NativeMarkdownDiagramRow>().single()
                assertEquals("Source overflow stays inside its scroller", row.width - row.paddingLeft - row.paddingRight, row.sourceScroll.width)
                assertTrue("The source viewport must stay inside the row", bounds(row).contains(bounds(row.sourceScroll)))
                assertTrue("Source uses its completed horizontal measurement", row.sourceScroll.getChildAt(0).layoutParams.width > 0)
            }
        }
        fun assertColors(redBlue: Boolean, target: View = view) {
            lateinit var copy: Bitmap
            onMain {
                val bitmap = requireNotNull(visibleBitmap(target))
                assertTrue("A real diagram needs nontrivial dimensions", bitmap.width > 16 && bitmap.height > 16)
                assertTrue("The row raster must remain bounded", bitmap.width.toLong() * bitmap.height <= 2_000_000)
                copy = requireNotNull(bitmap.copy(Bitmap.Config.ARGB_8888, false))
            }
            try {
                val pixels = IntArray(copy.width * copy.height)
                copy.getPixels(pixels, 0, copy.width, 0, 0, copy.width, copy.height)
                val red = pixels.count { Color.alpha(it) > 200 && Color.red(it) > 190 && Color.green(it) < 70 && Color.blue(it) < 70 }
                val blue = pixels.count { Color.alpha(it) > 200 && Color.blue(it) > 190 && Color.red(it) < 70 && Color.green(it) in 60..150 }
                val green = pixels.count { Color.alpha(it) > 200 && Color.green(it) > 120 && Color.red(it) < 70 && Color.blue(it) < 70 }
                val purple = pixels.count { Color.alpha(it) > 200 && Color.red(it) > 120 && Color.blue(it) > 120 && Color.green(it) < 70 }
                if (redBlue) {
                    assertTrue("Authored red and blue nodes must be rasterized, not a blank/source-only view", red > 30 && blue > 30)
                } else {
                    assertTrue("The replacement's green and purple nodes must render", green > 30 && purple > 30)
                    assertEquals("The retired red/blue content must not leak", 0, red + blue)
                }
            } finally { copy.recycle() }
        }
        fun capture(label: String, target: View = view) {
            checkDeadline()
            awaitStableLayout(target)
            captures?.capture(scenario, target, label)
            checkDeadline()
        }
    }

    /** Opt-in, bounded native View.draw evidence, never represented as a system screenshot. */
    private class Captures(private val folder: File, private val method: String) {
        fun recordUnsettled(scenario: ActivityScenario<ReaderTestActivity>, target: View, failure: String) {
            lateinit var geometry: JSONObject
            scenario.onActivity { geometry = diagramGeometry(target) }
            val indexFile = File(folder, "$method.json")
            val index = readIndex(indexFile)
            val failures = index.optJSONArray("unsettledLayouts") ?: JSONArray().also { index.put("unsettledLayouts", it) }
            failures.put(JSONObject().put("provenance", "Unsettled hierarchy geometry; no image captured")
                .put("failure", failure).put("hierarchy", geometry))
            indexFile.writeText(index.toString(2))
        }
        fun capture(scenario: ActivityScenario<ReaderTestActivity>, target: View, label: String) {
            require(label.matches(Regex("[a-z0-9-]{1,64}")))
            val file = File(folder, "$method-$label.png")
            check(!file.exists()) { "Capture would overwrite an existing artifact" }
            lateinit var bitmap: Bitmap
            var description = JSONObject()
            scenario.onActivity { activity ->
                check(target.isAttachedToWindow && target.width > 0 && target.height > 0)
                check(settledHierarchy(target)) { "Capture requires a settled native hierarchy" }
                val scale = min(1f, min(1200f / target.width, 1600f / target.height))
                bitmap = Bitmap.createBitmap((target.width * scale).toInt().coerceAtLeast(1), (target.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(Color.WHITE)
                val canvas = Canvas(bitmap)
                canvas.scale(scale, scale)
                target.draw(canvas)
                description = JSONObject().put("method", "View.draw").put("systemScreenshot", false)
                    .put("viewWidth", target.width).put("viewHeight", target.height).put("scale", scale)
                    .put("displayId", activity.window.decorView.display?.displayId).put("phase", label).put("file", file.name)
                    .put("width", bitmap.width).put("height", bitmap.height)
                    .put("settledPreDrawFrames", 2).put("hierarchy", diagramGeometry(target))
            }
            val bytes = try { ByteArrayOutputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)); output.toByteArray()
            } } finally { bitmap.recycle() }
            check(file.createNewFile())
            try { file.outputStream().use { it.write(bytes) } } catch (failure: Throwable) { file.delete(); throw failure }
            val sha256 = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
            description.put("sha256", sha256).put("bytes", bytes.size)
            InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                putString("alldoc.diagram.capture.path", "cache/${folder.name}/${file.name}")
                putString("alldoc.diagram.capture.sha256", sha256)
                putLong("alldoc.diagram.capture.bytes", bytes.size.toLong())
                putInt("alldoc.diagram.capture.width", description.getInt("width"))
                putInt("alldoc.diagram.capture.height", description.getInt("height"))
                putString("alldoc.diagram.capture.provenance", "View.draw")
            })
            val indexFile = File(folder, "$method.json")
            val index = readIndex(indexFile)
            index.getJSONArray("captures").put(description)
            indexFile.writeText(index.toString(2))
        }
        fun finish(successful: Boolean) {
            val indexFile = File(folder, "$method.json")
            val index = readIndex(indexFile).put("status", if (successful) "passed" else "failed")
            indexFile.writeText(index.toString(2))
            InstrumentationRegistry.getInstrumentation().addResults(Bundle().apply {
                putString("alldoc.diagram.captures", "cache/${folder.name}")
                putString("alldoc.diagram.captureMethod", "View.draw; native reader content only; not a system screenshot")
            })
        }
        private fun readIndex(file: File): JSONObject = if (file.exists()) {
            JSONObject(file.readText())
        } else JSONObject().put("test", "app.smallthingz.alldoc.ui.NativeMarkdownDiagramTest#$method").put("captures", JSONArray())
        companion object {
            fun create(method: String): Captures? {
                val nonce = InstrumentationRegistry.getArguments().getString("alldocDiagramCapture") ?: return null
                require(nonce.matches(Regex("[a-f0-9]{32}"))) { "alldocDiagramCapture must contain 32 lowercase hexadecimal characters" }
                require(method.matches(Regex("[A-Za-z0-9]{1,100}")))
                val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
                val folder = File(cache, "diagram-capture-$nonce")
                check(folder.canonicalFile.parentFile == cache.canonicalFile)
                val owner = File(folder, "owner.txt")
                if (folder.exists()) check(folder.isDirectory && owner.isFile && owner.length() == 32L && owner.readText() == nonce)
                else { check(folder.mkdir()); owner.writeText(nonce) }
                check(!File(folder, "$method.json").exists()) { "Use a fresh nonce for repeated test methods" }
                return Captures(folder, method)
            }
        }
    }

    companion object {
        private fun rowField(row: NativeMarkdownDiagramRow, name: String): Any? =
            NativeMarkdownDiagramRow::class.java.getDeclaredField(name).apply { isAccessible = true }.get(row)

        private fun assertDiagramCommandPaint(button: NativeMaterialButtonView, palette: ControlPalette, enabled: Boolean) {
            assertEquals(enabled, button.isEnabled)
            (NativeMaterialButtonView::class.java.getDeclaredField("colorMotion")
                .apply { isAccessible = true }.get(button) as? ViewColorTransition)?.doFrame(Long.MAX_VALUE)
            val fill = (NativeMaterialButtonView::class.java.getDeclaredField("paint")
                .apply { isAccessible = true }.get(button) as Paint).color
            val ink = NativeMaterialButtonView::class.java.getDeclaredField("displayedInk")
                .apply { isAccessible = true }.getInt(button)
            val grain = NativeMaterialButtonView::class.java.getDeclaredField("grainIntensity")
                .apply { isAccessible = true }.getFloat(button)
            assertEquals("Command owns the app backing", palette.raised, fill)
            val preset = ControlPalette::class.java.getDeclaredField("surfacePreset")
                .apply { isAccessible = true }.get(palette) as NativeSurfacePreset
            assertEquals("Shared foreground preset survives binding", preset.foregroundGrain, grain, 0f)
            val surface = AllDocAppearance.foregroundBackground(palette, fill).paintedTextSurface
            assertEquals("Final admission determines semantic ink with the shared contrast policy",
                textSurfaceForeground(surface, if (enabled) palette.content else palette.muted), ink)
            assertTrue("Actual command ink contrasts with both grain extremes",
                minOf(ColorUtils.calculateContrast(ink, (surface ushr 32).toInt()),
                    ColorUtils.calculateContrast(ink, surface.toInt())) >= 4.5)
        }

        private fun failureMessage(row: NativeMarkdownDiagramRow): String {
            val failure = requireNotNull(NativeMarkdownDiagramRow::class.java.getDeclaredField("error").apply { isAccessible = true }.get(row))
            return failure.javaClass.getDeclaredField("message").apply { isAccessible = true }.get(failure) as String
        }
        private fun failureMessageOnMain(fixture: Fixture, row: NativeMarkdownDiagramRow): String {
            lateinit var message: String
            fixture.onMain { message = failureMessage(row) }
            return message
        }
        private fun assertFailureDetails(row: NativeMarkdownDiagramRow, expected: String, expanded: Boolean) {
            val label = if (expanded) "Hide diagram error details" else "Show diagram error details"
            val control = button(row, label)
            assertTrue("Disclosure uses the shared native button", control is NativeMaterialButtonView)
            assertEquals(if (expanded) "Hide details" else "Details", control.label.getText())
            assertEquals(control.contentDescription.toString(), control.tooltipText?.toString())
            assertEquals(if (expanded) "Hide diagram error details" else "Show diagram error details", control.contentDescription.toString())
            assertEquals(if (expanded) "Expanded" else "Collapsed", ViewCompat.getStateDescription(control)?.toString())
            assertTrue("The details control remains fully visible", fullyVisible(control))
            assertTrue("Details retain a 48dp target", control.width >= control.context.readerDp(48) && control.height >= control.context.readerDp(48))
            assertCompleteText(control, "details control")
            val details = all(row).filterIsInstance<TextView>().single { it.text.toString() == expected }
            assertTrue("The full diagnostic uses shared native text", details is NativeText)
            assertTrue("The exact diagnostic can be selected", details.isTextSelectable)
            assertEquals(View.ACCESSIBILITY_LIVE_REGION_NONE, details.accessibilityLiveRegion)
            assertEquals(expected, details.text.toString())
            if (expanded) {
                assertEquals(View.VISIBLE, details.visibility)
                assertTrue("Expanded diagnostics are reachable in the viewport", actuallyVisible(details))
                assertCompleteText(details, "complete diagram diagnostic")
                assertEquals(expected, details.createAccessibilityNodeInfo().text.toString())
                val retry = all(row).filterIsInstance<NativeMaterialButtonView>().single { it.label.getText() == "Retry diagram" }
                if (retry.isShown) assertTrue("Retry stays before the expanded diagnostic", bounds(retry).bottom <= bounds(details).top)
            } else {
                assertEquals(View.GONE, details.visibility)
                assertFalse("Collapsed diagnostics are absent from accessibility", details.createAccessibilityNodeInfo().isVisibleToUser)
            }
        }
        private fun all(view: View): List<View> = buildList {
            add(view)
            if (view is ViewGroup) for (index in 0 until view.childCount) addAll(all(view.getChildAt(index)))
        }
        private fun actuallyVisible(view: View): Boolean = view.isShown && view.getGlobalVisibleRect(Rect())
        private fun bounds(view: View): Rect {
            val location = IntArray(2).also(view::getLocationOnScreen)
            return Rect(location[0], location[1], location[0] + view.width, location[1] + view.height)
        }
        private fun fullyVisible(view: View): Boolean {
            if (!view.isShown || view.width <= 0 || view.height <= 0) return false
            val visible = Rect()
            return view.getGlobalVisibleRect(visible) && visible == bounds(view)
        }
        private fun assertCompleteText(view: View, label: String) {
            if (view is NativeMaterialButtonView) {
                val paragraph = requireNotNull(view.label.currentParagraph) { "Missing $label layout" }
                assertTrue("The $label must have laid-out lines", paragraph.lineCount > 0)
                assertEquals("The $label must retain its complete text", view.label.getText().length,
                    paragraph.getLineEnd(paragraph.lineCount - 1))
                assertTrue("The $label must not be vertically clipped", view.label.height >= paragraph.height)
                for (line in 0 until paragraph.lineCount) assertFalse("The $label cannot be ellipsized", paragraph.isLineEllipsized(line))
                return
            }
            require(view is TextView)

            val layout = requireNotNull(view.layout) { "Missing $label layout" }
            assertEquals("The $label layout must match current text", view.text.toString(), layout.text.toString())
            assertTrue("The $label must have laid-out lines", layout.lineCount > 0)
            assertEquals("The $label must retain its complete text", view.text.length, layout.getLineEnd(layout.lineCount - 1))
            assertTrue("The $label must not be vertically clipped", view.height >= layout.height + view.totalPaddingTop + view.totalPaddingBottom)
            for (line in 0 until layout.lineCount) assertEquals("The $label cannot be ellipsized", 0, layout.getEllipsisCount(line))
        }
        private fun settledHierarchy(target: View): Boolean {
            if (!target.isAttachedToWindow || !actuallyVisible(target) || target.width <= 0 || target.height <= 0) return false
            for (node in all(target).filter { it.isShown }) {
                if (!node.isLaidOut || node.isLayoutRequested || node.isInLayout) return false
                if (node is androidx.recyclerview.widget.RecyclerView && (node.isComputingLayout ||
                    node.scrollState != androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE || node.itemAnimator?.isRunning == true)) return false
                if (node is TextView && node.width > 0 && node.height > 0 && node.text.isNotEmpty()) {
                    val layout = node.layout ?: return false
                    if (layout.text.toString() != node.text.toString()) return false
                }
                if (node is HorizontalScrollView) {
                    val child = node.getChildAt(0)
                    if (child is TextView && child.text.isNotEmpty() && child.layoutParams.width <= 0) return false
                }
            }
            return true
        }
        private fun layoutSnapshot(target: View): List<Int> = buildList {
            for (node in all(target).filter { it.isShown }) {
                add(System.identityHashCode(node)); add(node.left); add(node.top); add(node.width); add(node.height)
                add(node.scrollX); add(node.scrollY); add(node.alpha.toBits()); add(node.translationX.toBits()); add(node.translationY.toBits())
                if (node is TextView) {
                    add(node.text.toString().hashCode()); add(node.layout?.width ?: -1)
                    add(node.layout?.height ?: -1); add(node.layout?.lineCount ?: -1)
                }
            }
        }
        private fun diagramGeometry(target: View): JSONObject {
            fun rectangle(value: Rect) = JSONArray().put(value.left).put(value.top).put(value.right).put(value.bottom)
            fun nodeGeometry(node: View, sourceText: Boolean = false): JSONObject = JSONObject()
                .put("class", node.javaClass.simpleName).put("visibility", node.visibility).put("shown", node.isShown)
                .put("width", node.width).put("height", node.height).put("measuredWidth", node.measuredWidth).put("measuredHeight", node.measuredHeight)
                .put("layoutWidth", node.layoutParams?.width).put("layoutHeight", node.layoutParams?.height)
                .put("layoutRequested", node.isLayoutRequested).put("laidOut", node.isLaidOut).put("inLayout", node.isInLayout)
                .put("scrollX", node.scrollX).put("scrollY", node.scrollY).put("globalBounds", rectangle(bounds(node))).apply {
                    val visible = Rect()
                    put("globalVisibleBounds", if (node.getGlobalVisibleRect(visible)) rectangle(visible) else JSONObject.NULL)
                    if (node is TextView) {
                        put("textLength", node.text.length)
                        if (!sourceText) put("text", node.text.toString())
                        put("textLayoutWidth", node.layout?.width).put("textLayoutHeight", node.layout?.height)
                        put("lineCount", node.layout?.lineCount).put("layoutTextCurrent", node.layout?.text?.toString() == node.text.toString())
                    }
                }
            return nodeGeometry(target).apply {
                if (target is androidx.recyclerview.widget.RecyclerView) {
                    put("itemAnimatorRunning", target.itemAnimator?.isRunning == true)
                    put("computingLayout", target.isComputingLayout)
                    put("firstVisibleItem", (target.layoutManager as? androidx.recyclerview.widget.LinearLayoutManager)?.findFirstVisibleItemPosition())
                }
                put("diagramRows", JSONArray().apply {
                    for (row in all(target).filterIsInstance<NativeMarkdownDiagramRow>()) put(nodeGeometry(row).apply {
                        put("children", JSONArray().apply {
                            for (node in all(row).drop(1)) put(nodeGeometry(node, node.parent === row.sourceScroll))
                        })
                    })
                })
            }
        }
        private fun visibleText(view: View) = all(view).filterIsInstance<TextView>().filter(::actuallyVisible)
        private fun markerVisible(text: TextView, marker: String): Boolean {
            val offset = text.text.toString().indexOf(marker)
            if (offset < 0) return false
            val layout = text.layout ?: return false
            val line = layout.getLineForOffset(offset)
            val location = IntArray(2).also(text::getLocationOnScreen)
            val left = location[0] + text.totalPaddingLeft - text.scrollX
            val top = location[1] + text.totalPaddingTop - text.scrollY
            val first = layout.getPrimaryHorizontal(offset)
            val last = layout.getPrimaryHorizontal((offset + marker.length).coerceAtMost(layout.getLineEnd(line)))
            val markerBounds = Rect(left + minOf(first, last).toInt(), top + layout.getLineTop(line),
                left + maxOf(first, last).toInt(), top + layout.getLineBottom(line))
            val visible = Rect()
            return text.getGlobalVisibleRect(visible) && Rect.intersects(visible, markerBounds)
        }
        private fun button(view: View, action: String) = all(view).filterIsInstance<NativeMaterialButtonView>().single {
            it.isShown && (if (action == "Retry diagram") it.label.getText() else it.contentDescription.toString()) == action
        }
        private fun visibleBitmap(view: View): Bitmap? = all(view).filterIsInstance<ImageView>().firstNotNullOfOrNull {
            if (actuallyVisible(it) && !it.isLayoutRequested && it.width > 0 && it.height > 0 &&
                it.width == it.layoutParams.width && it.height == it.layoutParams.height)
                (it.drawable as? BitmapDrawable)?.bitmap?.takeUnless { bitmap -> bitmap.isRecycled } else null
        }
        private fun tap(root: ViewGroup, button: NativeMaterialButtonView) {
            val rect = Rect().also(button::getDrawingRect)
            root.offsetDescendantRectToMyCoords(button, rect)
            val start = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(start, start, MotionEvent.ACTION_DOWN, rect.exactCenterX(), rect.exactCenterY(), 0)
            val up = MotionEvent.obtain(start, start + 25, MotionEvent.ACTION_UP, rect.exactCenterX(), rect.exactCenterY(), 0)
            try { assertTrue(root.dispatchTouchEvent(down)); assertTrue(root.dispatchTouchEvent(up)) }
            finally { down.recycle(); up.recycle() }
        }
    }
}
