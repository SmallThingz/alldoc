package app.smallthingz.alldoc.ui

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextDirectionHeuristics
import android.text.TextUtils
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.ViewportState
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeGrainPreset
import smallthingz.ui.alldoc.AllDocPageStatusTextPainter
import smallthingz.ui.graphics.NoiseDrawable
import smallthingz.ui.graphics.NoiseTexture

/** Real mounted PageView/native glyph draws. Not renderer/device/performance qualification. */
@RunWith(AndroidJUnit4::class)
class NativePagePlaceholderForegroundGrainTest {
    @Test(timeout = 25_000)
    fun loadingAndFailureKeepNativeLayoutAndContrastWhileOnlyGlyphInkAcquiresGrain() = withFixture { f ->
        for (failed in listOf(false, true)) for (paper in listOf(Color.WHITE, 0xfff0dfc2.toInt(), Color.BLACK)) {
            f.bind(failed, paper)
            f.palette(foreground = 0f)
            val flat = f.status()
            assertEquals(if (failed) "Page unavailable" else "Loading page", flat.layout.text.toString())
            assertEquals(nativePagePlaceholderInk(paper), flat.ink)
            assertTrue("The real native layout must draw complete covered glyph pixels",
                flat.pixels.count { Color.alpha(it) == 255 } > 10)
            f.palette(foreground = .5f)
            val grain = f.status()
            assertSame("Foreground changes retain the exact StaticLayout", flat.layout, grain.layout)
            assertEquals(flat.geometry, grain.geometry)
            assertEquals(flat.ink, grain.ink)
            var changed = 0
            for (i in flat.pixels.indices) {
                assertEquals("Native glyph alpha/AA is retained at $i", Color.alpha(flat.pixels[i]), Color.alpha(grain.pixels[i]))
                if (Color.alpha(flat.pixels[i]) == 0) assertEquals("No paper rectangle is grained", flat.pixels[i], grain.pixels[i])
                if (Color.alpha(flat.pixels[i]) == 255 && flat.pixels[i] != grain.pixels[i]) changed++
            }
            assertTrue("The app-owned status ink must actually gain spatial texture", changed > 10)
            assertArrayEquals("A repeated native draw is stable", grain.pixels, f.status().pixels)
            f.palette(foreground = 0f)
            val restored = f.status()
            assertSame(flat.layout, restored.layout)
            assertArrayEquals("Foreground off/on/off restores the exact native pixels", flat.pixels, restored.pixels)
        }
    }

    @Test(timeout = 25_000)
    fun wrappedRtlStatusGrainIgnoresAppPaperAndDocumentPaperWithTheSameContrastInk() =
        withFixture(width = 112, height = 256, fontScale = 1.6f, direction = View.LAYOUT_DIRECTION_RTL) { f ->
            for (failed in listOf(false, true)) {
                f.bind(failed, Color.WHITE)
                f.palette(foreground = .5f)
                val reference = f.status()
                assertTrue("This is an actual nonempty native layout", reference.layout.height > 0)
                assertTrue("The narrow native status exercises wrapping or native ellipsizing",
                    reference.layout.lineCount > 1 || reference.layout.getEllipsisCount(0) > 0)
                for (theme in listOf(AppTheme.DARK, AppTheme.LIGHT)) for (appPaper in listOf(false, true)) {
                    f.bind(failed, 0xfff0dfc2.toInt()) // Same black contrast ink, different resolved document paper.
                    f.palette(foreground = .5f, background = if (appPaper) 1f else 0f, theme = theme, appPaper = appPaper)
                    val next = f.status()
                    assertEquals(reference.ink, next.ink)
                    assertSame("App/document paper does not reshape the generated label", reference.layout, next.layout)
                    assertEquals(reference.geometry, next.geometry)
                    assertArrayEquals("Foreground texture is independent of both paper choices", reference.pixels, next.pixels)
                    val clip = Rect(4, 4, f.rowWidth - 4, f.rowHeight - 4)
                    val clipped = f.status(clip)
                    for (y in 0 until f.rowHeight) for (x in 0 until f.rowWidth) {
                        val index = y * f.rowWidth + x
                        if (!clip.contains(x, y)) assertEquals("The real finite Canvas clip remains authoritative", 0, clipped.pixels[index])
                        else assertEquals("Clipping must not move the window-owned foreground texture", next.pixels[index], clipped.pixels[index])
                    }
                }
            }
        }

    @Test(timeout = 25_000)
    fun enablingStatusGrainCannotShadeOrReplaceAnAuthoredPageBitmap() = withFixture { f ->
        val source = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        for (y in 0 until source.height) for (x in 0 until source.width)
            source.setPixel(x, y, if ((x / 4 + y / 4) % 2 == 0) Color.rgb(20, 90, 170) else Color.rgb(240, 210, 90))
        try {
            f.bindImage(source)
            f.palette(foreground = 0f)
            val geometry = f.geometry()
            assertNotNull("The authored bitmap must have a real page transform", geometry)
            val generation = source.generationId
            val flat = f.pagePixels()
            assertTrue("The fixture actually painted authored blue pixels", flat.any { it == Color.rgb(20, 90, 170) })
            assertTrue("The fixture actually painted authored yellow pixels", flat.any { it == Color.rgb(240, 210, 90) })
            f.palette(foreground = .5f)
            assertArrayEquals("Authored document pixels are outside the generated-status painter", flat, f.pagePixels())
            assertSame("The source bitmap is retained", source, f.state.images.getValue(0).bitmap)
            assertEquals(generation, source.generationId)
            assertEquals(geometry, f.geometry())
            assertFalse(source.isRecycled)
        } finally {
            f.bind(failed = false, paper = Color.WHITE)
            source.recycle()
        }
    }

    @Test(timeout = 25_000)
    fun captionMaskIsNativeGlyphBoundedAndFlatDrawMatchesLegacyAcrossFontAndEllipsis() = withFixture { f ->
        f.onMain {
            val owner = f.owner()
            val painter = AllDocPageStatusTextPainter()
            val palette = NativeControlStyle(NativeReaderTheme.palette(owner.context,
                AppAppearance(AppTheme.DARK, tint = false))).palette
            val layouts = listOf(22f to Typeface.DEFAULT, 46f to Typeface.create("serif", Typeface.ITALIC),
                68f to Typeface.create("sans-serif", Typeface.BOLD)).map { (size, face) ->
                val paint = TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    textSize = size
                    typeface = face
                    color = Color.BLACK
                }
                val text = "Page unavailable"
                StaticLayout.Builder.obtain(text, 0, text.length, paint, 180)
                    .setIncludePad(false).setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_RTL)
                    .setMaxLines(2).setEllipsize(TextUtils.TruncateAt.END).setEllipsizedWidth(180).build()
            }
            // Returning to A after B/C must restore A's measured native ink extent.
            for (layout in layouts + layouts.first()) {
                fun frame(nativeReference: Boolean): IntArray {
                    val bitmap = Bitmap.createBitmap(1024, 2048, Bitmap.Config.ARGB_8888)
                    try {
                        val canvas = Canvas(bitmap)
                        canvas.clipRect(12, 18, 1012, 2030)
                        canvas.translate(120.25f, 800.5f) // Preserve native fractional placement.
                        if (nativeReference) layout.draw(canvas) else painter.draw(canvas, owner, layout)
                        return IntArray(bitmap.width * bitmap.height).also {
                            bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                        }
                    } finally { bitmap.recycle() }
                }
                val legacy = frame(nativeReference = true)
                painter.bind(palette.copy(surfacePreset = NativeGrainPreset(0f, 0f)))
                assertArrayEquals("The bounded layer must not clip fallback/italic/ellipsis or move native glyphs",
                    legacy, frame(nativeReference = false))
                painter.bind(palette.copy(surfacePreset = NativeGrainPreset(1f, .5f)))
                val grained = frame(nativeReference = false)
                var changed = 0
                for (i in legacy.indices) {
                    assertEquals("The existing native glyph alpha is the mask", Color.alpha(legacy[i]), Color.alpha(grained[i]))
                    if (Color.alpha(legacy[i]) == 0) assertEquals(legacy[i], grained[i])
                    if (Color.alpha(legacy[i]) == 255 && legacy[i] != grained[i]) changed++
                }
                assertTrue("A huge pane must not push a short label through the shared oversized-clip flat fallback", changed > 10)
                val bounds = painter.javaClass.getDeclaredField("clipBounds").apply { isAccessible = true }.get(painter) as Rect
                assertTrue("Mask allocation uses caption height, not2048-pixel pane height", bounds.height() < 400)
                assertTrue(bounds.width().toLong() * bounds.height() < 1_048_576L)
                assertSame(layout, painter.javaClass.getDeclaredField("cachedLayout").apply { isAccessible = true }.get(painter))
            }
        }
    }

    private data class StatusFrame(val pixels: IntArray, val layout: StaticLayout, val ink: Int,
        val geometry: List<Int>)

    private fun withFixture(width: Int = 320, height: Int = 280, fontScale: Float = 1f,
        direction: Int = View.LAYOUT_DIRECTION_LTR, block: (Fixture) -> Unit) {
        NoiseTexture.prepare()
        val end = SystemClock.uptimeMillis() + 5_000L
        while (NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND) == null && SystemClock.uptimeMillis() < end)
            SystemClock.sleep(16)
        assertNotNull("The real shared foreground texture must be ready", NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND))
        launchReaderTestActivity().use { scenario ->
            lateinit var fixture: Fixture
            scenario.onActivity { activity -> fixture = Fixture(activity, scenario, width, height, fontScale, direction) }
            try {
                fixture.awaitRow()
                block(fixture)
            } finally { fixture.onMain { fixture.close() } }
        }
    }

    private class Fixture(activity: ReaderTestActivity, private val scenario: ActivityScenario<ReaderTestActivity>,
        width: Int, height: Int, fontScale: Float, direction: Int) {
        private val context = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply {
            densityDpi = 160
            this.fontScale = fontScale // Fixture-local Resources only; no device/global override.
        })
        var state = NativeReaderPagesState(identity = 9311L, count = 1, page = 0, fraction = 0f,
            viewport = ViewportState(), positionRevision = 0L, images = emptyMap(), aspects = mapOf(0 to 1f),
            details = emptyMap(), text = emptyMap(), failedPages = emptySet(), searchHighlight = null,
            horizontal = true, active = true, accessiblePageText = false, retainInactiveRegions = false,
            paper = Color.WHITE, leadingInset = 0, trailingInset = 0, selectionInsets = ReaderSelectionToolbarInsets())
            private set
        private var renderRequests = 0
        private val pages = NativeReaderPages(context, NativeReaderPagesCallbacks(
            allowed = { it == state.identity && state.active }, visiblePages = { _, _ -> renderRequests++ },
            visibleRegions = { _, _ -> renderRequests++ }, position = { _, _, _ -> }, viewport = { _, _ -> },
            gestureEnd = {}, zoomAnimation = { _, _ -> }, currentPage = { _, _ -> }, navigationSettled = {},
            scrollDirection = { _, _ -> }, tap = {}, revealControls = { false }, retryPage = { _, _ -> },
            readText = null, requestPageText = { _, _ -> }, selectPageText = null))
        private val host = FrameLayout(activity)
        var rowWidth = 0
            private set
        var rowHeight = 0
            private set
        init {
            pages.layoutDirection = direction
            activity.setContentView(host)
            host.addView(pages, FrameLayout.LayoutParams(width, height))
            pages.bind(state)
        }
        fun onMain(block: () -> Unit) { scenario.onActivity { block() } }
        private fun row(): ViewGroup = requireNotNull(pages.findViewHolderForAdapterPosition(0)).itemView as ViewGroup
        fun owner(): View = row() // Only used inside onMain by the native-layout adapter regression.
        fun awaitRow() {
            val end = SystemClock.uptimeMillis() + 5_000L
            while (true) {
                var ready = false
                onMain {
                    val child = pages.findViewHolderForAdapterPosition(0)?.itemView
                    ready = pages.isAttachedToWindow && child?.isAttachedToWindow == true &&
                        child.width > 0 && child.height > 0 && !pages.isLayoutRequested && !child.isLayoutRequested &&
                        !pages.hasPendingAdapterUpdates()
                    if (ready) { rowWidth = requireNotNull(child).width; rowHeight = child.height }
                }
                if (ready) return
                check(SystemClock.uptimeMillis() < end) { "Mounted placeholder row did not settle" }
                SystemClock.sleep(16)
            }
        }
        fun bind(failed: Boolean, paper: Int) {
            onMain {
                state = state.copy(images = emptyMap(), paper = paper, failedPages = if (failed) setOf(0) else emptySet())
                pages.bind(state)
            }
            awaitRow()
        }
        fun bindImage(source: Bitmap) {
            onMain {
                state = state.copy(images = mapOf(0 to ReaderPageImage(source)), failedPages = emptySet(), paper = Color.WHITE)
                pages.bind(state)
            }
            awaitRow()
        }
        fun palette(foreground: Float, background: Float = 0f, theme: AppTheme = AppTheme.DARK, appPaper: Boolean = false) = onMain {
            val child = row()
            val retry = child.getChildAt(0)
            val requests = renderRequests
            val bounds = Rect(child.left, child.top, child.right, child.bottom)
            val colors = NativeReaderTheme.palette(context, AppAppearance(theme, tint = false, paper = appPaper))
            pages.applyPalette(colors.copy(colorScheme = colors.colorScheme.copy(
                surfacePreset = NativeGrainPreset(backgroundGrain = background, foregroundGrain = foreground))))
            assertSame(child, row())
            assertSame(retry, child.getChildAt(0))
            assertEquals(bounds, Rect(child.left, child.top, child.right, child.bottom))
            assertFalse("Only paint invalidation is needed", child.isLayoutRequested)
            assertFalse(pages.isLayoutRequested)
            assertEquals("A foreground rebind must not request document raster work", requests, renderRequests)
        }
        fun status(clip: Rect? = null): StatusFrame {
            var frame: StatusFrame? = null
            onMain {
                val child = row()
                val bitmap = Bitmap.createBitmap(child.width, child.height, Bitmap.Config.ARGB_8888)
                try {
                    val canvas = Canvas(bitmap)
                    if (clip != null) canvas.clipRect(clip)
                    val draw = child.javaClass.getDeclaredMethod("drawPlaceholder", Canvas::class.java,
                        NativeReaderPagesState::class.java).apply { isAccessible = true }
                    draw.invoke(child, canvas, state) // Actual production layout construction and painter call.
                    val field = child.javaClass.getDeclaredField("placeholderLayout").apply { isAccessible = true }
                    val layout = requireNotNull(field.get(child) as? StaticLayout)
                    val paint = child.javaClass.getDeclaredField("placeholderPaint").apply { isAccessible = true }.get(child) as TextPaint
                    val pixels = IntArray(bitmap.width * bitmap.height)
                    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                    frame = StatusFrame(pixels, layout, paint.color,
                        listOf(child.left, child.top, child.right, child.bottom, layout.width, layout.height, layout.lineCount))
                } finally { bitmap.recycle() }
            }
            return requireNotNull(frame)
        }
        fun geometry(): NativePageGeometry? {
            var result: NativePageGeometry? = null
            onMain { result = pages.pageGeometry(0) }
            return result
        }
        fun pagePixels(): IntArray {
            var pixels: IntArray? = null
            onMain {
                val bitmap = Bitmap.createBitmap(pages.width, pages.height, Bitmap.Config.ARGB_8888)
                try {
                    pages.draw(Canvas(bitmap))
                    pixels = IntArray(bitmap.width * bitmap.height).also {
                        bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                    }
                } finally { bitmap.recycle() }
            }
            return requireNotNull(pixels)
        }
        fun close() { pages.dispose(); host.removeView(pages) }
    }
}
