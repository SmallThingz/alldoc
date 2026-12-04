package app.smallthingz.alldoc.ui

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.graphics.ColorUtils
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.ViewportState
import app.smallthingz.alldoc.theme.PaperTexture
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeGrainPreset
import smallthingz.ui.components.NativeSurface
import kotlin.math.roundToInt

/** Mounted native painting checks. Hardware elevation-shadow appearance remains physical UI QA. */
@RunWith(AndroidJUnit4::class)
class NativePageDecorationTest {
    @Test fun normalPageUsesSquareSharedSurfaceAndOutlineChangesOnlyPaint() = withFixture { fixture ->
        fixture.bind(horizontal = false, rotation = 0, zoom = 1f, aspect = 1f)
        fixture.awaitPage()
        fixture.onMain {
            val child = fixture.child()
            assertSharedSurface(child, 2f)
            assertEquals(Rect(0, 0, 240, 240), Rect(child.left, child.top, child.right, child.bottom))
        }
        fixture.draw().let { image ->
            try { assertPixel("The default outline is transparent", Color.WHITE, image, 0, 120) }
            finally { image.recycle() }
        }
        fixture.onMain {
            val child = fixture.child()
            val bounds = Rect(child.left, child.top, child.right, child.bottom)
            val geometry = requireNotNull(fixture.pages.pageGeometry(0))
            val requests = fixture.renderRequests
            assertFalse(fixture.pages.isLayoutRequested)
            assertFalse(child.isLayoutRequested)
            fixture.pages.setPageOutlineColor(OUTLINE)
            assertEquals("A color change must not admit raster work", requests, fixture.renderRequests)
            assertFalse("A color change must not request reader layout", fixture.pages.isLayoutRequested)
            assertFalse("A color change must not request page layout", child.isLayoutRequested)
            assertEquals(bounds, Rect(child.left, child.top, child.right, child.bottom))
            assertEquals("Decoration must retain the page transform", geometry, fixture.pages.pageGeometry(0))
        }
        fixture.draw().let { image ->
            try {
                assertPixel("The supplied alpha is applied exactly once", EDGE_ON_WHITE, image, 0, 120)
                assertPixel("The outline stays one physical pixel wide", Color.WHITE, image, 1, 120)
                assertPixel("The paper interior stays unchanged", Color.WHITE, image, 120, 120)
            } finally { image.recycle() }
        }
    }

    @Test fun presentationEdgesFollowRotatedPaperWithoutFramingItsLetterboxes() = withFixture { fixture ->
        fixture.onMain { fixture.pages.setPageOutlineColor(OUTLINE) }
        for (rotation in 0..3) for (zoom in listOf(1f, .75f)) {
            fixture.bind(horizontal = true, rotation = rotation, zoom = zoom,
                aspect = if (rotation % 2 == 0) 2f else .5f)
            fixture.awaitPage()
            lateinit var paper: Rect
            fixture.onMain {
                val child = fixture.child()
                assertSharedSurface(child, 0f)
                assertEquals("Presentation keeps its complete slot", Rect(0, 0, 240, 240),
                    Rect(child.left, child.top, child.right, child.bottom))
                val geometry = requireNotNull(fixture.pages.pageGeometry(0))
                assertEquals(rotation, geometry.rotation)
                assertEquals(zoom, fixture.state.viewport.zoom, 0f)
                paper = projectedPaper(geometry)
                assertEquals(if (zoom == 1f) Rect(68, 16, 172, 224) else Rect(81, 42, 159, 198), paper)
            }
            fixture.draw().let { image ->
                try {
                    val x = paper.centerX()
                    val y = paper.centerY()
                    val label = "rotation=$rotation zoom=$zoom"
                    assertPixel("Left source edge: $label", EDGE_ON_WHITE, image, paper.left, y)
                    assertPixel("Right source edge: $label", EDGE_ON_WHITE, image, paper.right - 1, y)
                    assertPixel("Top source edge: $label", EDGE_ON_WHITE, image, x, paper.top)
                    assertPixel("Bottom source edge: $label", EDGE_ON_WHITE, image, x, paper.bottom - 1)
                    assertPixel("Inside left edge remains paper: $label", Color.WHITE, image, paper.left + 1, y)
                    assertPixel("Inside top edge remains paper: $label", Color.WHITE, image, x, paper.top + 1)
                    assertPixel("One-pixel shadow neighborhood: $label", SHADOW_ON_MARGIN, image, paper.left - 1, y)
                    assertPixel("Two-pixel shadow neighborhood: $label", SHADOW_ON_MARGIN, image, paper.left - 2, y)
                    assertPixel("Shadow stops outside its two-pixel spread: $label", MARGIN, image, paper.left - 3, y)
                    assertPixel("The presentation slot must not get a left frame: $label", MARGIN, image, 0, y)
                    assertPixel("The presentation slot must not get a top frame: $label", MARGIN, image, x, 0)
                    assertPixel("The presentation interior stays unchanged: $label", Color.WHITE, image, x, y)
                } finally { image.recycle() }
            }
        }
    }

    @Test fun pageOutlineRetainsAppGrainAcrossDocumentPaperChanges() = withFixture { fixture ->
        awaitReaderArtworkTexture()
        fixture.bind(horizontal = true, rotation = 1, zoom = .75f, aspect = .5f)
        fixture.awaitPage()
        lateinit var paper: Rect
        lateinit var page: ViewGroup
        lateinit var retry: View
        lateinit var geometry: NativePageGeometry
        fixture.onMain {
            geometry = requireNotNull(fixture.pages.pageGeometry(0))
            paper = projectedPaper(geometry)
            page = fixture.child() as ViewGroup
            retry = page.getChildAt(0)
            fixture.pages.setPageOutlineColor(OUTLINE)
        }
        fun setForegroundGrain(amount: Float) = fixture.onMain {
            val requests = fixture.renderRequests
            fixture.applyOutlineGrain(amount)
            assertEquals(requests, fixture.renderRequests)
            assertFalse(fixture.pages.isLayoutRequested)
            assertFalse(page.isLayoutRequested)
            assertSame(page, fixture.child())
            assertSame(retry, page.getChildAt(0))
            assertEquals(geometry, fixture.pages.pageGeometry(0))
        }
        val whiteFlat = fixture.pixels()
        setForegroundGrain(.5f)
        val whiteGrain = fixture.pixels()

        val paperInk = Color.rgb(32, 32, 32)
        val textured = Bitmap.createBitmap(IntArray(16 * 16) { index ->
            PaperTexture.pixel(paperInk, index % 16, index / 16, 100, paperInk)
        }, 16, 16, Bitmap.Config.ARGB_8888)
        val texturedBare: IntArray
        val texturedGrain: IntArray
        try {
            fixture.bindPaper(textured, paperInk)
            fixture.onMain { fixture.pages.setPageOutlineColor(Color.TRANSPARENT) }
            texturedBare = fixture.pixels()
            fixture.onMain { fixture.pages.setPageOutlineColor(OUTLINE) }
            texturedGrain = fixture.pixels()
        } finally {
            fixture.restorePaper()
            textured.recycle()
        }
        assertArrayEquals("Restoring document paper restores the grained frame", whiteGrain, fixture.pixels())
        setForegroundGrain(0f)
        assertArrayEquals("Turning off foreground grain restores the flat frame", whiteFlat, fixture.pixels())

        val width = 240
        fun offset(x: Int, y: Int) = y * width + x
        val middle = (paper.left + 2 until paper.right - 2).map { offset(it, paper.centerY()) }
        assertTrue("The alternate raster must show document paper texture",
            middle.map { texturedBare[it] }.toSet().size > 1)
        for (index in whiteFlat.indices) {
            val x = index % width
            val y = index / width
            val onFrame = paper.contains(x, y) &&
                (x == paper.left || x == paper.right - 1 || y == paper.top || y == paper.bottom - 1)
            if (!onFrame) {
                assertEquals("Flat paper and letterbox pixel $x,$y", whiteFlat[index], whiteGrain[index])
                assertEquals("Textured paper and letterbox pixel $x,$y", texturedBare[index], texturedGrain[index])
            }
        }
        val horizontal = paper.left + 2 until paper.right - 2
        val vertical = paper.top + 2 until paper.bottom - 2
        val sides = listOf(horizontal.map { offset(it, paper.top) }, horizontal.map { offset(it, paper.bottom - 1) },
            vertical.map { offset(paper.left, it) }, vertical.map { offset(paper.right - 1, it) })
        for (side in sides) {
            assertTrue("Each side acquires spatial grain", side.map { whiteGrain[it] }.toSet().size > 1)
            assertTrue("Grain changes the existing artwork", side.any { whiteGrain[it] != whiteFlat[it] })
            for (index in side) for (shift in listOf(0, 8, 16)) {
                val bright = (whiteGrain[index] ushr shift) and 255
                val texturedPixel = (texturedGrain[index] ushr shift) and 255
                val bare = (texturedBare[index] ushr shift) and 255
                // Changing the underlay transmits only the fraction left by the same half-alpha ink.
                assertEquals("Only the underlay term changes at pixel $index, channel $shift",
                    (255 - bare) * (255 - Color.alpha(OUTLINE)) / 255f, (bright - texturedPixel).toFloat(), 2f)
            }
        }
    }

    private fun withFixture(block: (Fixture) -> Unit) {
        val supplied = InstrumentationRegistry.getArguments().getString("alldocDeadlineElapsedMs")
        val deadline = supplied?.let { requireNotNull(it.toLongOrNull()) { "Invalid supplied decoration-test deadline" } }
            ?: Long.MAX_VALUE
        check(SystemClock.elapsedRealtime() < deadline) { "Decoration-test deadline has expired" }
        val source = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var fixture: Fixture
                scenario.onActivity { activity -> fixture = Fixture(activity, scenario, source, deadline) }
                try { block(fixture) } finally { scenario.onActivity { fixture.close() } }
            }
        } finally { source.recycle() }
    }

    private class Fixture(activity: ReaderTestActivity, private val scenario: ActivityScenario<ReaderTestActivity>,
        private val source: Bitmap, private val deadline: Long) {
        var state = NativeReaderPagesState(identity = 900L, count = 1, page = 0, fraction = 0f,
            viewport = ViewportState(), positionRevision = 0L, images = mapOf(0 to ReaderPageImage(source)),
            aspects = mapOf(0 to 1f), details = emptyMap(), text = emptyMap(), failedPages = emptySet(),
            searchHighlight = null, horizontal = false, active = true, accessiblePageText = false,
            retainInactiveRegions = false, paper = Color.WHITE, leadingInset = 0, trailingInset = 0,
            selectionInsets = ReaderSelectionToolbarInsets())
        var renderRequests = 0
            private set
        private val pixelContext = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply { densityDpi = 160 })
        private val appPalette = NativeReaderTheme.palette(pixelContext, AppAppearance(AppTheme.DARK, tint = false))
        val pages = NativeReaderPages(pixelContext, NativeReaderPagesCallbacks(
            allowed = { it == state.identity && state.active },
            visiblePages = { _, _ -> renderRequests++ }, visibleRegions = { _, _ -> renderRequests++ },
            position = { id, page, fraction -> if (id == state.identity) state = state.copy(page = page, fraction = fraction) },
            viewport = { id, value -> if (id == state.identity) state = state.copy(viewport = value) },
            gestureEnd = {}, zoomAnimation = { _, _ -> }, currentPage = { _, _ -> }, navigationSettled = {},
            scrollDirection = { _, _ -> }, tap = {}, revealControls = { false }, retryPage = { _, _ -> },
            readText = null, requestPageText = { _, _ -> }, selectPageText = null))
        private val host = FrameLayout(activity)
        init {
            pages.setBackgroundColor(MARGIN)
            applyOutlineGrain(0f)
            activity.setContentView(host)
            host.addView(pages, FrameLayout.LayoutParams(240, 240))
        }
        fun onMain(block: () -> Unit) {
            checkDeadline()
            scenario.onActivity { block() }
            checkDeadline()
        }
        fun bind(horizontal: Boolean, rotation: Int, zoom: Float, aspect: Float) = onMain {
            state = state.copy(identity = state.identity + 1, positionRevision = state.positionRevision + 1,
                page = 0, fraction = 0f, viewport = ViewportState(zoom = zoom, rotation = rotation),
                horizontal = horizontal, aspects = mapOf(0 to aspect))
            pages.bind(state)
        }
        fun applyOutlineGrain(amount: Float) {
            pages.applyPalette(appPalette.copy(colorScheme = appPalette.colorScheme.copy(
                surfacePreset = NativeGrainPreset(backgroundGrain = 1f, foregroundGrain = amount))))
        }
        fun bindPaper(image: Bitmap, color: Int) = onMain {
            state = state.copy(images = mapOf(0 to ReaderPageImage(image)), paper = color)
            pages.bind(state)
        }
        fun restorePaper() = bindPaper(source, Color.WHITE)
        fun child(): View = requireNotNull(pages.findViewHolderForAdapterPosition(0)).itemView
        fun awaitPage() {
            val conditionDeadline = SystemClock.elapsedRealtime() + 5_000L
            while (true) {
                var ready = false
                onMain {
                    val child = pages.findViewHolderForAdapterPosition(0)?.itemView
                    ready = pages.isAttachedToWindow && pages.isShown && pages.width == 240 && pages.height == 240 &&
                        child != null && child.width == 240 && child.height == 240 && pages.pageGeometry(0) != null &&
                        !pages.isLayoutRequested && !child.isLayoutRequested && !pages.hasPendingAdapterUpdates()
                }
                if (ready) return
                check(SystemClock.elapsedRealtime() < conditionDeadline) { "The native decoration fixture did not lay out" }
                SystemClock.sleep(16)
            }
        }
        fun draw(): Bitmap {
            var image: Bitmap? = null
            try {
                onMain {
                    val target = Bitmap.createBitmap(pages.width, pages.height, Bitmap.Config.ARGB_8888)
                    image = target
                    pages.draw(Canvas(target))
                }
                return requireNotNull(image)
            } catch (failure: Throwable) {
                image?.recycle()
                throw failure
            }
        }
        fun pixels(): IntArray {
            val image = draw()
            try {
                return IntArray(image.width * image.height).also {
                    image.getPixels(it, 0, image.width, 0, 0, image.width, image.height)
                }
            } finally { image.recycle() }
        }
        fun close() { pages.dispose(); host.removeView(pages) }
        private fun checkDeadline() = check(SystemClock.elapsedRealtime() < deadline) { "Supplied decoration-test deadline expired" }
    }

    companion object {
        private val OUTLINE = 0x80ff00ff.toInt()
        private val MARGIN = 0xffd9f4d2.toInt()
        private val EDGE_ON_WHITE = ColorUtils.compositeColors(OUTLINE, Color.WHITE)
        private val SHADOW_ON_MARGIN = ColorUtils.compositeColors(Color.argb(46, 0, 0, 0), MARGIN)

        private fun assertSharedSurface(child: View, elevation: Float) {
            assertTrue("The mounted page must use the shared NativeSurface", child is NativeSurface)
            assertEquals(elevation, child.elevation, .0001f)
            assertEquals(0, child.paddingLeft + child.paddingTop + child.paddingRight + child.paddingBottom)
            val outline = Outline().apply { alpha = 1f } // View.rebuildOutline sets this before calling the provider.
            requireNotNull(child.outlineProvider).getOutline(child, outline)
            val bounds = Rect()
            assertTrue("The surface outline must remain rectangular", outline.getRect(bounds))
            assertEquals(Rect(0, 0, child.width, child.height), bounds)
            assertEquals("Rounded page clipping would remove source pixels", 0f, outline.radius, 0f)
            assertEquals(1f, outline.alpha, 0f)
        }
        private fun projectedPaper(geometry: NativePageGeometry): Rect {
            val source = geometry.source
            val points = listOf(geometry.itemAt(source.left, source.top), geometry.itemAt(source.right, source.top),
                geometry.itemAt(source.left, source.bottom), geometry.itemAt(source.right, source.bottom))
            val bounds = RectF(points.minOf { it.x }, points.minOf { it.y }, points.maxOf { it.x }, points.maxOf { it.y })
            for (value in listOf(bounds.left, bounds.top, bounds.right, bounds.bottom))
                assertEquals("The fixture must place its paper on the pixel grid", value.roundToInt().toFloat(), value, .0001f)
            return Rect(bounds.left.roundToInt(), bounds.top.roundToInt(), bounds.right.roundToInt(), bounds.bottom.roundToInt())
        }
        private fun assertPixel(message: String, expected: Int, image: Bitmap, x: Int, y: Int) {
            val actual = image.getPixel(x, y)
            assertEquals("$message (alpha)", Color.alpha(expected).toFloat(), Color.alpha(actual).toFloat(), 2f)
            assertEquals("$message (red)", Color.red(expected).toFloat(), Color.red(actual).toFloat(), 2f)
            assertEquals("$message (green)", Color.green(expected).toFloat(), Color.green(actual).toFloat(), 2f)
            assertEquals("$message (blue)", Color.blue(expected).toFloat(), Color.blue(actual).toFloat(), 2f)
        }
    }
}
