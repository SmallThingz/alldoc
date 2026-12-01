package app.smallthingz.alldoc.ui

import android.os.SystemClock
import android.content.res.Configuration
import android.view.View
import android.widget.TextView
import android.graphics.RectF
import androidx.recyclerview.widget.RecyclerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.engine.DocumentNote
import app.smallthingz.alldoc.engine.DocumentNotes
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeCircularProgress
import smallthingz.ui.components.NativeMaterialButtonView
import smallthingz.ui.components.NativeText
import smallthingz.ui.components.NativeDarkSurfacePreset
import smallthingz.ui.graphics.NoiseDrawable
import smallthingz.ui.components.NativeTextStyle
import smallthingz.ui.controls.ControlPalette
import smallthingz.ui.unit.Density
import smallthingz.ui.unit.sp
import smallthingz.ui.animation.view.ViewColorTransition
import app.smallthingz.alldoc.state.AppTheme

@RunWith(AndroidJUnit4::class)
class NativeNotesComponentTest {
    private val info = DocumentInfo("Slides", "application/test", "PPTX", 3, true, "FULL", supportsNotes = true)

    @Test fun currentPageAndAllNotesKeepUnpagedCommentsAndNavigate(): Unit = fixture().use { f ->
        f.notes = DocumentNotes(listOf(DocumentNote("First speaker", "speaker-note", location = "Slide 1", page = 0),
            DocumentNote("Second speaker", "speaker-note", location = "Slide 2", page = 1), DocumentNote("Document comment")))
        f.bind()
        f.await { f.visible("First speaker") && f.visible("Document comment") }
        assertFalse(f.visible("Second speaker"))
        f.assertUnchangedBindDoesNotDispatchRows()
        f.assertFilterState("Show all notes", selected = false)
        f.click("Show all notes")
        f.await { f.visible("Second speaker") && f.visible("Page 2") }
        f.assertFilterState("Show current page notes", selected = true)
        assertFalse(f.visible("Slide 2"))
        f.click("Page 2")
        f.await { f.page == 1 && f.visible("Slide 2") }
        assertFalse(f.visible("Page 2"))
        f.click("Show current page notes")
        f.await { f.visible("Second speaker") && !f.visible("First speaker") }
        f.assertFilterState("Show all notes", selected = false)
        Unit
    }

    @Test fun retainedFilterPaintFollowsAdmissionAcrossThemeChanges() = fixture().use { f ->
        f.notes = DocumentNotes(listOf(DocumentNote("Current note", page = 0), DocumentNote("Other note", page = 1)))
        f.bind()
        f.await { f.visible("Current note") && f.visible("Show all notes") }
        f.click("Show all notes")
        f.await { f.visible("Other note") && f.visible("Show current page notes") }
        f.assertFilterAdmissionPaintTransitions()
        f.assertFilterState("Show current page notes", selected = true)
        f.click("Show current page notes")
        f.await { f.visible("Current note") && !f.visible("Other note") }
    }

    @Test fun loadingEmptyUnsupportedAndWarningsRemainDistinct() = fixture().use { f ->
        f.loading = true; f.bind(); f.await { f.visible("Loading…") }
        f.assertLoadingIndicator()
        f.loading = false; f.bind(); f.await { f.visible("No notes.") && !f.hasVisibleLoadingIndicator() }
        f.notes = DocumentNotes(warnings = listOf("Notes could not be loaded.")); f.bind()
        f.await { f.visible("Notes could not be loaded.") }
        assertFalse(f.visible("No notes."))
        f.supported = false; f.bind()
        f.await { f.visible("Notes and comments are not supported for this format.") }
    }

    @Test fun failedLoadOffersRetryAndSuccessfulParserWarningsDoNot() = fixture().use { f ->
        f.notes = DocumentNotes(warnings = listOf("Notes could not be loaded."))
        f.failed = true; f.bind()
        f.await { f.visible("Notes could not be loaded.") && f.visible("Retry notes") }
        assertFalse(f.visible("No notes."))
        f.click("Retry notes")
        f.await { f.visible("Loading…") && !f.visible("Retry notes") }
        assertEquals(1, f.retries)
        f.loading = false; f.bind()
        f.await { f.visible("Notes could not be loaded.") && f.visible("Retry notes") }
        f.click("Retry notes")
        f.await { f.visible("Loading…") }
        assertEquals(2, f.retries)
        f.notes = DocumentNotes(listOf(DocumentNote("Recovered note")), warnings = listOf("Unsupported annotation omitted."))
        f.failed = false; f.loading = false; f.bind()
        f.await { f.visible("Recovered note") && f.visible("Unsupported annotation omitted.") }
        assertFalse(f.visible("Retry notes"))
    }

    @Test fun shortAndLongNotesMeasureWithinTheViewportCap() = fixture(fontScale = 2f).use { f ->
        val first = DocumentNote("Brief speaker note", "speaker-note", location = "Slide 1", page = 0)
        val other = DocumentNote("Another slide", "speaker-note", location = "Slide 2", page = 1)
        f.notes = DocumentNotes(listOf(first, other)); f.bind()
        f.await { f.visible("Brief speaker note") && f.visible("Show all notes") }
        val shortHeight = f.measureHeight(320, 480)
        assertTrue("Short notes return unused space", shortHeight < f.pixels(480) * .3f)
        f.assertFilterTargetAndNoOverlap("Brief speaker note")
        f.click("Show all notes"); f.await { f.visible("Slide 1") }
        f.click("Show current page notes"); f.await { !f.visible("Slide 1") }
        f.notes = DocumentNotes(List(24) { DocumentNote("Note ${it + 1}", page = 0) } +
            DocumentNote("End of notes", page = 0) + other)
        f.bind()
        val longHeight = f.measureHeight(320, 480)
        assertTrue("Long notes need more height", longHeight > shortHeight)
        assertTrue("Long notes leave most of the viewport available", longHeight <= f.pixels(480) * .35f + 1)
        val filterBounds = f.bounds("Show all notes")
        f.scrollTo(24)
        f.await { f.visible("End of notes") }
        assertEquals("The filter remains fixed while the notes scroll", filterBounds, f.bounds("Show all notes"))
    }

    @Test fun noteRowsAndMessagesUseSharedTypographyAtEverySupportedScale() {
        for (scale in listOf(1f, 1.5f, 2f)) fixture(fontScale = scale).use { f ->
            f.notes = DocumentNotes(listOf(
                DocumentNote("First line\nSecond line", author = "Note author", page = 0),
                DocumentNote("Other page note", author = "Other author", page = 1)),
                warnings = listOf("Parser warning"))
            f.bind()
            f.await { f.visible("First line\nSecond line") && f.visible("Parser warning") }
            f.assertSharedText("First line\nSecond line", NativeTextStyle(14f, 20f, letterSpacingSp = .25f))
            f.assertSharedText("Note author", NativeTextStyle(12f, 16f, 500, letterSpacingSp = .5f))
            f.assertSharedText("Parser warning", NativeTextStyle(12f, 16f, letterSpacingSp = .4f))
            // The real adapter rebind must not restore linear overrides on an existing row.
            f.click("Show all notes")
            f.await { f.visible("Other page note") && f.visible("Page 2") }
            f.assertSharedText("Other page note", NativeTextStyle(14f, 20f, letterSpacingSp = .25f))
            f.click("Page 2")
            f.await { f.page == 1 && !f.visible("Page 2") }
            f.assertSharedText("Other page note", NativeTextStyle(14f, 20f, letterSpacingSp = .25f))
        }
    }

    @Test fun noteDividerReceivesThePaneForegroundPolicyOnSameColorRebind() {
        awaitReaderArtworkTexture()
        fixture().use { f ->
            f.notes = DocumentNotes(listOf(DocumentNote("Divider owner", author = "Author", page = 0)))
            f.bind()
            f.await { f.visible("Divider owner") }
            f.assertDividerForegroundRebind()
        }
    }

    @Test fun notePaletteIdentitySurvivesHolderRebindAndRefreshesOnlyAtPolicyBoundaries() {
        fixture().use { f ->
            f.notes = DocumentNotes(listOf(DocumentNote("Palette owner", page = 0)))
            f.bind()
            f.await { f.visible("Palette owner") }
            f.assertRetainedDividerPaletteIdentity()
        }
    }

    private fun fixture(fontScale: Float = 1f) = Fixture(fontScale)
    private inner class Fixture(fontScale: Float) : AutoCloseable {
        private val scenario = launchReaderTestActivity()
        private lateinit var pane: NativeReaderNotesPane
        var notes = DocumentNotes()
        var page = 0
        var loading = false
        var supported = true
        var failed = false
        var retries = 0
        private var active = true
        init { scenario.onActivity { activity ->
            val configuration = Configuration(activity.resources.configuration).apply { this.fontScale = fontScale }
            pane = NativeReaderNotesPane(activity.createConfigurationContext(configuration))
            activity.setContentView(pane)
        } }
        fun bind() = scenario.onActivity {
            pane.bind(info.copy(supportsNotes = supported), notes, loading, page, 14L, active, { true },
                { value -> page = value; bindOnUi() }, if (failed) ({ retries++; loading = true; bindOnUi() }) else null,
                {}, 0)
        }
        fun assertRetainedDividerPaletteIdentity() = scenario.onActivity {
            // Observe the production pane cache, without adding a test-only product accessor.
            val field = NativeReaderNotesPane::class.java.getDeclaredField("controls").apply { isAccessible = true }
            fun current() = field.get(pane) as ControlPalette
            val initial = current()
            assertEquals("Initial unbound pane uses the common system palette",
                nativeSystemControlPalette(pane.context), initial)
            val recycler = nativeTestViews(pane).filterIsInstance<RecyclerView>().single()
            recycler.itemAnimator = null
            @Suppress("UNCHECKED_CAST")
            val adapter = requireNotNull(recycler.adapter) as RecyclerView.Adapter<RecyclerView.ViewHolder>
            val holder = requireNotNull(recycler.findViewHolderForAdapterPosition(0))
            repeat(3) {
                adapter.bindViewHolder(holder, 0)
                assertSame("Ordinary Row.Note binding must reuse the pane palette", initial, current())
            }
            val dark = NativeReaderTheme.palette(pane.context, AppTheme.DARK)
            val flat = dark.copy(colorScheme = dark.colorScheme.copy(
                surfacePreset = NativeDarkSurfacePreset.Amoled.copy(foregroundGrain = 0f)))
            pane.applyPalette(flat)
            val flatControls = current()
            assertNotSame(initial, flatControls)
            assertEquals(NativeControlStyle(flat).palette, flatControls)
            pane.applyPalette(flat)
            adapter.bindViewHolder(holder, 0)
            assertSame("Equal palette and holder bind retain identity", flatControls, current())
            val noisyPreset = NativeDarkSurfacePreset.Amoled.copy(foregroundGrain = .5f)
            val noisy = flat.copy(colorScheme = flat.colorScheme.copy(surfacePreset = noisyPreset))
            pane.applyPalette(noisy)
            val noisyControls = current()
            assertNotSame("Foreground-only updates must refresh the cache", flatControls, noisyControls)
            assertEquals(flatControls.copy(surfacePreset = noisyPreset), noisyControls)
            assertEquals(.5f, noisyPreset.foregroundGrain, 0f)
            adapter.bindViewHolder(holder, 0)
            assertSame(noisyControls, current())
            // Notification itself refreshes before the next bind, even if colors stay equal.
            pane.dispatchConfigurationChanged(Configuration(pane.resources.configuration))
            val configured = current()
            assertNotSame(noisyControls, configured)
            assertEquals(noisyControls, configured)
            bindOnUi()
            adapter.bindViewHolder(holder, 0)
            assertSame("Configuration refresh is not repeated per row", configured, current())
        }
        fun assertDividerForegroundRebind() {
            // This checks adapter paint binding, not RecyclerView change-animation replacement.
            scenario.onActivity { nativeTestViews(pane).filterIsInstance<RecyclerView>().single().itemAnimator = null }
            lateinit var divider: View
            var background: android.graphics.drawable.Drawable? = null
            var flat: IntArray? = null
            var grain: IntArray? = null
            for (intensity in listOf(0f, .5f, 0f)) {
                scenario.onActivity {
                    val dark = NativeReaderTheme.palette(pane.context, AppTheme.DARK)
                    val colors = dark.copy(colorScheme = dark.colorScheme.copy(
                        surfacePreset = NativeDarkSurfacePreset.Amoled.copy(foregroundGrain = intensity)))
                    pane.applyPalette(colors)
                }
                androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity {
                    val row = nativeTestViews(pane).filterIsInstance<NativeReaderNoteView>().single()
                    val current = row.getChildAt(3)
                    if (background == null) { divider = current; background = current.background }
                    else { assertSame(divider, current); assertSame(background, current.background) }
                    assertTrue(current.background is NoiseDrawable)
                    val pixels = noteDividerPixels(current)
                    if (intensity == 0f) {
                        assertEquals("Pane flat policy reaches the child-owned divider", 1, pixels.toSet().size)
                        if (flat == null) flat = pixels else assertArrayEquals("Off/on/off restores exact original fill", flat, pixels)
                    } else {
                        assertTrue("Foreground-only change must update opaque divider pixels", pixels.toSet().size > 1)
                        assertFalse(requireNotNull(flat).contentEquals(pixels))
                        grain = pixels
                    }
                }
            }
            assertNotNull("Positive-grain branch exercised", grain)
        }
        fun assertSharedText(value: String, style: NativeTextStyle) = scenario.onActivity {
            val actual = requireNotNull(visibleMatch(value)) as TextView
            val reference = NativeText(pane.context, nativeSystemControlPalette(pane.context), style).apply { text = value }
            reference.measure(View.MeasureSpec.makeMeasureSpec(actual.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            assertEquals("Shared nonlinear size for $value", with(Density(pane.context)) { style.sizeSp.sp.toPx() },
                actual.textSize, .01f)
            assertEquals(reference.lineHeight, actual.lineHeight)
            assertEquals(reference.letterSpacing, actual.letterSpacing, .0001f)
            assertEquals(reference.baseline, actual.baseline)
            assertEquals(reference.layout.lineCount, actual.layout.lineCount)
            if (actual.layout.lineCount > 1) {
                assertEquals("Shared multiline baseline spacing", reference.layout.getLineBaseline(1) - reference.layout.getLineBaseline(0),
                    actual.layout.getLineBaseline(1) - actual.layout.getLineBaseline(0))
            }
        }
        fun assertUnchangedBindDoesNotDispatchRows() = scenario.onActivity {
            val adapter = requireNotNull(nativeTestViews(pane).filterIsInstance<RecyclerView>().single().adapter)
            var changes = 0
            val observer = object : RecyclerView.AdapterDataObserver() {
                override fun onItemRangeChanged(positionStart: Int, itemCount: Int, payload: Any?) { changes++ }
            }
            adapter.registerAdapterDataObserver(observer)
            try {
                bindOnUi()
                assertEquals("The same Notes rows must keep their mounted bindings", 0, changes)
            } finally {
                adapter.unregisterAdapterDataObserver(observer)
            }
        }
        private fun bindOnUi() {
            pane.bind(info.copy(supportsNotes = supported), notes, loading, page, 14L, active, { true },
                { value -> page = value; bindOnUi() }, if (failed) ({ retries++; loading = true; bindOnUi() }) else null,
                {}, 0)
        }
        fun visible(text: String): Boolean {
            var found = false
            scenario.onActivity { found = visibleMatch(text) != null }
            return found
        }
        fun click(text: String) = scenario.onActivity {
            val view = requireNotNull(visibleMatch(text))
            assertTrue("Could not click $text", view.performClick())
        }
        private fun visibleMatch(text: String): View? {
            val matches = nativeTestViews(pane).filter {
                ((it as? TextView)?.text?.toString() == text || it.contentDescription?.toString() == text) &&
                    nativeTestBounds(it) != null
            }.toList()
            check(matches.size <= 1) { "More than one visible Notes element matches $text" }
            return matches.singleOrNull()
        }
        fun assertFilterState(label: String, selected: Boolean) = scenario.onActivity {
            val view = requireNotNull(visibleMatch(label))
            assertTrue("Notes filter must use the shared icon component", view is NativeMaterialButtonView)
            val filter = view as NativeMaterialButtonView
            val pixels = android.graphics.Bitmap.createBitmap(filter.width, filter.height, android.graphics.Bitmap.Config.ARGB_8888)
            filter.draw(android.graphics.Canvas(pixels))
            val center = pixels.width / 2
            val glyphTop = (pixels.height - filter.context.readerDp(24)) / 2
            org.junit.Assert.assertNotEquals("Notes filter must paint its FilterList bars", pixels.getPixel(center, glyphTop + filter.context.readerDp(7)),
                pixels.getPixel(center, glyphTop + filter.context.readerDp(9)))
            pixels.recycle()
            assertEquals("Notes filter selection must reflect all-notes mode", selected, filter.isSelected)
        }
        fun assertFilterAdmissionPaintTransitions() = scenario.onActivity {
            val filter = requireNotNull(visibleMatch("Show current page notes")) as NativeMaterialButtonView
            fun assertState(enabled: Boolean, ink: Int) {
                assertSame("State changes retain the filter", filter, visibleMatch("Show current page notes"))
                assertTrue(filter.isAttachedToWindow && filter.isShown)
                assertEquals(enabled, filter.isEnabled)
                assertTrue("State/theme changes keep all-notes selection", filter.isSelected)
                val node = requireNotNull(filter.createAccessibilityNodeInfo()) {
                    "The mounted notes filter must expose an accessibility node"
                }
                try {
                    assertEquals("Mounted filter exposes its final admission", enabled, node.isEnabled)
                    assertTrue(node.isSelected)
                } finally { node.recycle() }
                (NativeMaterialButtonView::class.java.getDeclaredField("colorMotion")
                    .apply { isAccessible = true }.get(filter) as ViewColorTransition).doFrame(Long.MAX_VALUE)
                assertEquals("The retained glyph paints final semantic ink", ink,
                    NativeMaterialButtonView::class.java.getDeclaredField("displayedInk")
                        .apply { isAccessible = true }.getInt(filter))
                if (!enabled) {
                    assertFalse("Disabled filter rejects activation", filter.performClick())
                    assertTrue("A rejected activation must not change the notes filter", filter.isSelected)
                }
            }
            val light = NativeReaderTheme.palette(pane.context, AppTheme.LIGHT)
            val dark = NativeReaderTheme.palette(pane.context, AppTheme.DARK)
            val lightControls = NativeControlStyle(light).palette
            val darkControls = NativeControlStyle(dark).palette
            pane.applyPalette(light)
            assertState(true, lightControls.content)
            active = false; bindOnUi(); pane.applyPalette(light)
            assertState(false, lightControls.muted)
            active = true; bindOnUi(); pane.applyPalette(light)
            assertState(true, lightControls.content)
            // A new palette while inactive must not leave muted ink after reactivation.
            active = false; bindOnUi(); pane.applyPalette(dark)
            assertState(false, darkControls.muted)
            active = true; bindOnUi(); pane.applyPalette(dark)
            assertState(true, darkControls.content)
            pane.applyPalette(light)
            assertState(true, lightControls.content)
        }

        fun assertLoadingIndicator() = scenario.onActivity {
            val indicators = nativeTestViews(pane).filterIsInstance<NativeCircularProgress>()
                .filter { nativeTestBounds(it) != null }.toList()
            assertEquals("Loading Notes must show one shared progress indicator", 1, indicators.size)
            val indicator = indicators.single()
            val diameter = pixelsOnUi(20)
            assertEquals(diameter, indicator.measuredWidth)
            assertEquals(diameter, indicator.measuredHeight)
            assertEquals(0, indicator.paddingLeft)
            assertEquals(0, indicator.paddingTop)
            assertEquals(0, indicator.paddingRight)
            assertEquals(0, indicator.paddingBottom)
            val node = indicator.createAccessibilityNodeInfo()
            try {
                assertEquals("android.widget.ProgressBar", node.className.toString())
                assertNull("Notes loading must not claim a numeric range", node.rangeInfo)
            } finally { node.recycle() }
        }
        fun hasVisibleLoadingIndicator(): Boolean {
            var found = false
            scenario.onActivity {
                found = nativeTestViews(pane).filterIsInstance<NativeCircularProgress>()
                    .any { nativeTestBounds(it) != null }
            }
            return found
        }
        fun pixels(dp: Int): Int {
            var result = 0
            scenario.onActivity { result = (dp * it.resources.displayMetrics.density + .5f).toInt() }
            return result
        }
        fun measureHeight(widthDp: Int, viewportHeightDp: Int): Int {
            var result = 0
            scenario.onActivity {
                val cap = (pixelsOnUi(viewportHeightDp) * .35f).toInt()
                result = pane.desiredHeight(pixelsOnUi(widthDp), cap)
            }
            return result
        }
        fun assertFilterTargetAndNoOverlap(note: String) = scenario.onActivity {
            val filter = requireNotNull(visibleMatch("Show all notes"))
            val text = requireNotNull(visibleMatch(note))
            val filterBounds = requireNotNull(nativeTestBounds(filter))
            val textBounds = requireNotNull(nativeTestBounds(text))
            assertTrue("Filter must not cover note text", filterBounds.left >= textBounds.right)
            val target = pixelsOnUi(48)
            assertTrue("Filter must retain a 48dp target", filterBounds.width() >= target && filterBounds.height() >= target)
        }
        fun bounds(text: String): RectF {
            var result: RectF? = null
            scenario.onActivity {
                val view = requireNotNull(visibleMatch(text))
                result = nativeTestBounds(view)
            }
            return requireNotNull(result)
        }
        fun scrollTo(position: Int) = scenario.onActivity {
            nativeTestViews(pane).filterIsInstance<RecyclerView>().single().scrollToPosition(position)
        }
        private fun pixelsOnUi(dp: Int) = (dp * pane.resources.displayMetrics.density + .5f).toInt()
        fun await(condition: () -> Boolean) {
            val end = SystemClock.uptimeMillis() + 5000
            while (!condition()) {
                assertTrue("Notes did not settle", SystemClock.uptimeMillis() < end)
                SystemClock.sleep(16)
            }
        }
        override fun close() { scenario.onActivity { pane.release() }; scenario.close() }
    }
}
