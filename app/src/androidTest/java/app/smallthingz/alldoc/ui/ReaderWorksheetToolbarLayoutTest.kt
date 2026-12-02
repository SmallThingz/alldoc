package app.smallthingz.alldoc.ui

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.CancellationSignal
import android.os.SystemClock
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import smallthingz.ui.components.NativeMaterialButtonView
import smallthingz.ui.components.NativeSurface
import smallthingz.ui.components.NativeText
import smallthingz.ui.animation.ColorTransition
import smallthingz.ui.animation.view.ViewColorTransition
import smallthingz.ui.controls.ControlPalette
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.controls.textSurfaceForeground
import smallthingz.ui.controls.textSurfaceRange
import androidx.core.graphics.ColorUtils
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.engine.DocumentSession
import app.smallthingz.alldoc.engine.SheetCellRange
import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetInfo
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.engine.WorkbookInfo
import app.smallthingz.alldoc.sources.PreparedDocument
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.SheetPosition
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Native component layout and input checks; successful clipboard delivery is covered separately. */
@RunWith(AndroidJUnit4::class)
class ReaderWorksheetToolbarLayoutTest {
    @Test fun textGeometryRejectsClippedAndEllipsizedLabels() {
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                val column = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                fun label(value: String) = TextView(activity).apply { text = value; isSingleLine = true }
                val good = label("Copy")
                val ellipsized = label("A deliberately long action").apply { ellipsize = TextUtils.TruncateAt.END }
                val clipped = label("Clipped action")
                column.addView(good, LinearLayout.LayoutParams(240, 60))
                column.addView(ellipsized, LinearLayout.LayoutParams(40, 60))
                column.addView(FrameLayout(activity).apply {
                    clipChildren = true
                    addView(clipped, FrameLayout.LayoutParams(160, 60))
                }, LinearLayout.LayoutParams(40, 60))
                activity.setContentView(column)
            }
            await { onActivity(scenario) { findText(it.window.decorView, "Copy")?.layout != null } }
            scenario.onActivity { activity ->
                val root = activity.window.decorView
                assertTextGeometry(requireNotNull(findText(root, "Copy")), "Copy")
                assertThrows(AssertionError::class.java) {
                    assertTextGeometry(requireNotNull(findText(root, "A deliberately long action")), "A deliberately long action")
                }
                assertThrows(AssertionError::class.java) {
                    assertTextGeometry(requireNotNull(findText(root, "Clipped action")), "Clipped action")
                }
            }
        }
    }

    @Test fun selectionActionsFitAtLargeFontAndKeepTheNormalCompactLayout() {
        for (large in listOf(false, true)) {
            val selected = if (large) SheetCellRange(0, 99_999, 702, 100_000, 702) else SheetCellRange(0, 0, 0, 1, 0)
            withHost(large, selected) { fixture, session, scenario, host ->
                select(scenario, host)
                await { onActivity(scenario) { selectionState(host).contains("selected ${worksheetSelectionLabel(selected)}") } }
                scenario.onActivity {
                    val copy = requireButton(host, "Copy")
                    val clear = requireButton(host, "Clear")
                    assertButtonGeometry(copy, host); assertButtonGeometry(clear, host)
                    assertDisjoint(fullBounds(copy), fullBounds(clear))
                    if (!large) {
                        val label = requireNotNull(findText(host, worksheetSelectionLabel(selected)))
                        assertTrue("Normal selection label and controls stay on one row",
                            fullBounds(label).centerY() in fullBounds(copy).top..fullBounds(copy).bottom)
                    }
                    assertTrue(copy.performClick())
                }
                await { session.reads.size == 1 }
                assertEquals(selected, session.reads[0])
                await { onActivity(scenario) { findButton(host, "Retry copy") != null } }
                scenario.onActivity { assertTrue(requireButton(host, "Retry copy").performClick()) }
                await { session.reads.size == 2 }
                assertEquals(selected, session.reads[1])
                scenario.onActivity { assertTrue(requireButton(host, "Select text").performClick()) }
                await { session.reads.size == 3 && onActivity(scenario) { findButton(host, "Retry text") != null } }
                assertEquals(SheetCellRange(0, selected.firstRow, selected.firstColumn), session.reads[2])
                session.textAvailable.set(true)
                scenario.onActivity { assertTrue(requireButton(host, "Retry text").performClick()) }
                await { onActivity(scenario) { host.findViewById<TextView>(R.id.worksheet_selected_text)?.isShown == true } }
                scenario.onActivity {
                    val field = requireNotNull(host.findViewById<TextView>(R.id.worksheet_selected_text))
                    assertEquals("A \"quoted\" 😀\nsecond\tline", field.text.toString())
                    assertTrue("Cell text must remain inside its viewport", contains(fullBounds(host), visibleBounds(field)))
                    assertTrue("Escape closes text first", key(host, KeyEvent.KEYCODE_ESCAPE))
                    assertTrue(selectionState(host).contains("selected"))
                    assertFalse(field.isShown)
                    assertTrue(requireButton(host, "Clear").performClick())
                    assertFalse(selectionState(host).contains("selected"))
                }
                assertEquals(4, session.reads.size)
                fixture.act { assertEquals(selected.sheet, it.sheetPosition.sheet) }
            }
        }
        val unreliable = SheetCellRange(0, 0, 0, 1, 0)
        for ((textCapability, windowedText) in listOf(true to false, false to false, true to true)) {
            withHost(false, unreliable, omittedMergeBounds = unreliable,
                textCapability = textCapability, windowedText = windowedText) { fixture, session, scenario, host ->
                fixture.act {
                    assertEquals(textCapability, it.info?.textAvailable)
                    assertEquals(windowedText, it.info?.windowedText)
                }
                select(scenario, host)
                await { onActivity(scenario) { selectionState(host).contains("selected ${worksheetSelectionLabel(unreliable)}") } }
                scenario.onActivity {
                    val expectedLabel = worksheetSelectionLabel(unreliable) +
                        if (textCapability && !windowedText) "\nUse Text view to copy" else ""
                    assertNotNull("The hint must match this prepared document's capability", findText(host, expectedLabel))
                    assertFalse("Incomplete merge geometry must not enable Copy", requireButton(host, "Copy").isEnabled)
                    assertFalse("The existing cell-text geometry gate is unchanged", requireButton(host, "Select text").isEnabled)
                    assertTrue(requireButton(host, "Clear").isEnabled)
                    val node = host.worksheet.createAccessibilityNodeInfo()
                    try { assertFalse(node.actionList.any { it.label == "Copy selected cells" }) }
                    finally { node.recycle() }
                }
                assertTrue("A hint does not request cell text", session.reads.isEmpty())
            }
        }
    }

    @Test fun equalControlTextBindsKeepCompleteWarningsAndClosedCellStable() {
        val ordinary = SheetCellRange(0, 0, 0, 1, 0)
        val oversized = SheetCellRange(0, 0, 0, SheetCellRange.MAX_CELLS.toInt(), 0)
        for ((selected, omitted, suffix) in listOf(
            Triple(ordinary, false, ""),
            Triple(oversized, false, "\nToo many cells"),
            Triple(ordinary, true, "\nUse Text view to copy"),
            Triple(oversized, true, "\nUse Text view to copy")
        )) withHost(false, selected, omittedMergeBounds = if (omitted) selected else null) { fixture, session, scenario, host ->
            select(scenario, host)
            val expected = worksheetSelectionLabel(selected) + suffix
            await { onActivity(scenario) { findText(host, expected)?.let { it.layout != null && !it.isLayoutRequested } == true } }
            scenario.onActivity {
                val label = hostField(host, "label") as TextView
                val cell = hostField(host, "cell") as TextView
                val error = hostField(host, "error") as TextView
                assertTextGeometry(label, expected, singleLine = false)
                val labels = TextChanges()
                val cells = TextChanges()
                val errors = TextChanges()
                label.addTextChangedListener(labels)
                cell.addTextChangedListener(cells)
                error.addTextChangedListener(errors)
                try {
                    repeat(8) { host.bind(fixture.reader, true) }
                    assertEquals("Equal binds must not reset/append a warning", emptyList<String>(), labels.values)
                    assertEquals("Closed empty text must not be rewritten", emptyList<String>(), cells.values)
                    assertEquals("An unchanged empty error must not be rewritten", emptyList<String>(), errors.values)
                    assertEquals(expected, label.text.toString())
                    assertEquals("Selected cells ${worksheetSelectionLabel(selected)}",
                        (hostField(host, "selectionOverlay") as View).contentDescription.toString())
                    assertEquals(!omitted && selected.cellCount <= SheetCellRange.MAX_CELLS,
                        requireButton(host, "Copy").isEnabled)
                    assertTrue(requireButton(host, "Clear").performClick())
                    assertEquals(listOf(""), labels.values)
                    assertFalse(selectionState(host).contains("selected"))
                    assertNull((hostField(host, "selectionOverlay") as View).contentDescription)
                    repeat(8) { host.bind(fixture.reader, true) }
                    assertEquals(listOf(""), labels.values)
                } finally {
                    label.removeTextChangedListener(labels)
                    cell.removeTextChangedListener(cells)
                    error.removeTextChangedListener(errors)
                }
            }
            // Reselect through the real accessibility action, not a copied formatter.
            val reselected = onActivityValue(scenario) {
                TextChanges().also { (hostField(host, "label") as TextView).addTextChangedListener(it) }
            }
            select(scenario, host)
            await { onActivity(scenario) { findText(host, expected)?.let { it.layout != null && !it.isLayoutRequested } == true } }
            scenario.onActivity {
                val label = hostField(host, "label") as TextView
                assertEquals("A changed warning is published whole, without an intermediate base label",
                    listOf(expected), reselected.values)
                assertTextGeometry(label, expected, singleLine = false)
                label.removeTextChangedListener(reselected)
                assertFalse((hostField(host, "cell") as TextView).hasFocus())
            }
            assertTrue("Label binds do not extract cell text", session.reads.isEmpty())
        }
    }

    @Test fun toolbarFocusKeepsCopyAndEscapeWithTheCurrentWorksheetSelection() {
        val selected = SheetCellRange(0, 0, 0)
        withHost(true, selected) { fixture, session, scenario, host ->
            scenario.onActivity {
                assertEquals(2f, host.resources.configuration.fontScale, .001f)
            }
            for ((index, label) in listOf("Clear", "Copy").withIndex()) {
                select(scenario, host)
                val before = onActivityValue(scenario) { host.worksheet.currentPosition }
                scenario.onActivity {
                    val button = requireButton(host, label)
                    assertTrue("Toolbar button receives focus", button.requestFocus())
                    assertTrue("Focused toolbar Copy must consume Ctrl+C", key(host, KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON))
                }
                await { session.reads.size == index + 1 }
                assertEquals(selected, session.reads.last())
                scenario.onActivity {
                    assertEquals("Selection keys do not pan", before, host.worksheet.currentPosition)
                    assertTrue("Escape clears selection", key(host, KeyEvent.KEYCODE_ESCAPE))
                    assertFalse(selectionState(host).contains("selected"))
                    assertSame("Worksheet receives focus when the toolbar closes", host.worksheet, host.findFocus())
                }
                await { onActivity(scenario) { !host.isLayoutRequested } }
                scenario.onActivity { assertSame("Worksheet retains focus after layout", host.worksheet, host.findFocus()) }
            }
            select(scenario, host)
            scenario.onActivity {
                assertTrue(requireButton(host, "Clear").requestFocus())
                host.bind(fixture.reader, false)
                key(host, KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON)
                key(host, KeyEvent.KEYCODE_ESCAPE)
                assertTrue("Inactive Escape retains the selection", selectionState(host).contains("selected"))
            }
            assertEquals(2, session.reads.size)
        }
    }

    @Test fun unchangedStatusInsetsAvoidLayoutWhileChangedMarginsStillApply() {
        for (reason in listOf(null, "Worksheet render failed")) {
            withHost(false, SheetCellRange(0, 0, 0), reason) { fixture, _, scenario, host ->
                fixture.await { if (reason == null) it.sheetFrame != null else it.sheetsError == reason }
                scenario.onActivity {
                    host.bind(fixture.reader, true)
                    val status = hostField(host, "status") as NativeSurface
                    assertEquals(if (reason == null) View.GONE else View.VISIBLE, status.visibility)
                    val width = host.width
                    val height = host.height
                    assertTrue(width > 0 && height > 0)
                    fun clearStatusLayoutRequest() {
                        // GONE children can be skipped by a parent traversal. Lay out this
                        // owned child explicitly so a stale flag cannot make the test pass.
                        status.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                        status.layout(0, 0, status.measuredWidth, status.measuredHeight)
                        assertFalse("Establish a clean child layout state", status.isLayoutRequested)
                    }
                    fun verifyMargins(expected: ReaderSelectionToolbarInsets) {
                        val params = status.layoutParams as FrameLayout.LayoutParams
                        assertEquals(expected.left, params.leftMargin)
                        assertEquals(expected.top, params.topMargin)
                        assertEquals(expected.right, params.rightMargin)
                        assertEquals(expected.bottom, params.bottomMargin)
                        assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, params.width)
                        assertEquals(ViewGroup.LayoutParams.WRAP_CONTENT, params.height)
                        assertEquals(android.view.Gravity.BOTTOM, params.gravity)
                    }
                    val initial = host.selectionInsets
                    clearStatusLayoutRequest()
                    repeat(16) {
                        host.selectionInsets = initial.copy()
                        verifyMargins(initial)
                        assertFalse("Equal insets must not request status layout, visibility=${status.visibility}",
                            status.isLayoutRequested)
                    }
                    // Compare the actual LayoutParams, not just the last assigned inset value.
                    (status.layoutParams as FrameLayout.LayoutParams).leftMargin = initial.left + 1
                    host.selectionInsets = initial.copy()
                    assertTrue("A stale margin must be repaired even for equal inset values", status.isLayoutRequested)
                    verifyMargins(initial)
                    var next = initial
                    for (axis in 0..4) {
                        next = when (axis) {
                            0 -> next.copy(left = next.left + 11)
                            1 -> next.copy(top = next.top + 13)
                            2 -> next.copy(right = next.right + 17)
                            3 -> next.copy(bottom = next.bottom + 19)
                            else -> initial
                        }
                        clearStatusLayoutRequest()
                        host.selectionInsets = next
                        assertTrue("Changed margin $axis must request layout", status.isLayoutRequested)
                        verifyMargins(next)
                        if (status.visibility == View.VISIBLE) {
                            host.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                            host.layout(host.left, host.top, host.left + width, host.top + height)
                            assertEquals(host.paddingLeft + next.left, status.left)
                            assertEquals(width - host.paddingRight - next.right, status.right)
                            assertEquals(height - host.paddingBottom - next.bottom, status.bottom)
                        }
                        clearStatusLayoutRequest()
                        host.selectionInsets = next.copy()
                        assertFalse("Equal nonzero margins must also avoid layout", status.isLayoutRequested)
                    }
                }
            }
        }
    }

    @Test fun worksheetFailureKeepsItsRemedyVisibleWithAndWithoutRetainedPixels() {
        val reason = "Worksheet formatting exceeds the visible-cell limit; zoom in or reduce the print range"
        val changedReason = "Worksheet fixture retry failed"
        val selected = SheetCellRange(0, 0, 0)
        for (retained in listOf(false, true)) withHost(true, selected, if (retained) null else reason) { fixture, session, scenario, host ->
            fun bind(active: Boolean) {
                if (retained) {
                    val palette = NativeControlStyle(NativeReaderTheme.palette(host.context, fixture.reader.appAppearance)).palette
                    host.bind(fixture.reader, active, palette)
                } else host.bind(fixture.reader, active)
            }
            if (retained) {
                fixture.await { it.sheetFrame != null && !it.sheetsLoading }
                verifyIdleControlsAcrossRasterAndHostChanges(fixture, scenario, host, ::bind)
                session.failure = reason
                fixture.act { it.requestSheetViewport(SheetViewport(0, 4000.0, 4000.0, 1.0, 300, 300)) }
            }
            fixture.await { it.sheetsError != null }
            val (status, errorView, retryView) = onActivityValue(scenario) {
                if (retained) assertNotNull("The error arrived with a published worksheet frame", fixture.reader.sheetFrame)
                bind(true)
                Triple(hostField(host, "status") as View, hostField(host, "error") as TextView,
                    hostField(host, "retry") as NativeMaterialButtonView)
            }
            // The retained-frame error panel starts GONE and needs a traversal after this bind.
            val layoutViews = listOf(host, status, errorView, retryView, retryView.label)
            await {
                onActivity(scenario) { activity ->
                    val token = activity.window.decorView.windowToken
                    token != null && layoutViews.all {
                        it.windowToken == token && it.isShown && it.isLaidOut && !it.isLayoutRequested &&
                            it.width > 0 && it.height > 0
                    } && errorView.layout != null && retryView.label.currentParagraph != null
                }
            }
            val changes = TextChanges()
            scenario.onActivity {
                val message = requireNotNull(findText(host, reason))
                val retry = requireButton(host, "Retry")
                assertTrue(retry.isEnabled)
                assertEquals("Retry worksheet", retry.contentDescription?.toString())
                assertTextGeometry(message, reason, singleLine = false)
                assertButtonGeometry(retry, host)
                assertDisjoint(fullBounds(message), fullBounds(retry))
                assertNull(findText(host, "Worksheet unavailable"))
                message.addTextChangedListener(changes)
                repeat(8) { bind(true) }
                assertEquals("An equal error must not replace its line-height text buffer",
                    emptyList<String>(), changes.values)
                bind(false)
                assertFalse("Inactive retry must be disabled", retry.isEnabled)
                val palette = NativeControlStyle(NativeReaderTheme.palette(host.context, fixture.reader.appAppearance)).palette
                assertActionInk(retry, palette.muted)
                assertFalse("Inactive retry rejects direct activation", retry.performClick())
                bind(true)
                assertActionInk(retry, palette.content)
                session.failure = changedReason
                assertTrue(retry.performClick())
            }
            fixture.await { it.sheetsError == changedReason }
            scenario.onActivity {
                bind(true)
                assertEquals(listOf(changedReason), changes.values)
                assertNotNull(findText(host, changedReason))
                changes.values.clear()
                repeat(8) { bind(true) }
                assertTrue(changes.values.isEmpty())
                assertTrue(requireButton(host, "Retry").performClick())
            }
            fixture.await { it.sheetsError == null && it.sheetFrame != null && !it.sheetsLoading }
            scenario.onActivity {
                bind(true)
                assertEquals(listOf(""), changes.values)
                val error = hostField(host, "error") as TextView
                assertEquals("", error.text.toString())
                assertFalse((hostField(host, "status") as View).isShown)
                changes.values.clear()
                repeat(8) { bind(true) }
                assertTrue(changes.values.isEmpty())
                error.removeTextChangedListener(changes)
            }
        }
    }

    private fun verifyIdleControlsAcrossRasterAndHostChanges(
        fixture: ReaderPersistenceTest.Fixture, scenario: ActivityScenario<ReaderTestActivity>,
        host: NativeWorksheetHost, bind: (Boolean) -> Unit,
    ) {
        val probe = "Hidden Copy bind probe"
        val copy = onActivityValue(scenario) {
            fixture.reader.updateAppAppearance(AppAppearance(AppTheme.LIGHT, tint = false))
            bind(true)
            all(host).filterIsInstance<NativeMaterialButtonView>().single { it.label.getText() == "Copy" }.also {
                assertFalse(it.isShown)
                assertFalse(it.isEnabled)
                assertEquals("Copy", it.contentDescription?.toString())
                // An ordinary control bind writes the canonical caption even when Copy is hidden.
                it.contentDescription = probe
            }
        }
        for (zoom in listOf(.5f, 1f)) {
            val previous = onActivityValue(scenario) {
                val reader = fixture.reader
                val frame = requireNotNull(reader.sheetFrame)
                reader.updateSheetPosition(reader.sheetPosition.copy(zoom = zoom))
                bind(true)
                frame
            }
            fixture.await { reader ->
                val frame = reader.sheetFrame
                frame != null && frame !== previous && frame.viewport.scale != previous.viewport.scale && !reader.sheetsLoading
            }
            scenario.onActivity {
                bind(true)
                assertSame("The worksheet received the new model frame", requireNotNull(fixture.reader.sheetFrame),
                    field(NativeWorksheetView::class.java, host.worksheet, "frame"))
                assertEquals(zoom, host.worksheet.currentPosition.zoom, .001f)
                assertFalse(copy.isShown)
                assertEquals("Raster publications can reuse the hidden controls", probe, copy.contentDescription?.toString())
            }
        }

        scenario.onActivity {
            val reader = fixture.reader
            reader.updateAppAppearance(AppAppearance(AppTheme.DARK, tint = false))
            val dark = NativeControlStyle(NativeReaderTheme.palette(host.context, reader.appAppearance)).palette
            bind(true)
            assertEquals("A palette change refreshes the caption", "Copy", copy.contentDescription?.toString())
            assertActionInk(copy, dark.muted)

            copy.contentDescription = probe
            val direction = if (host.layoutDirection == View.LAYOUT_DIRECTION_RTL) View.LAYOUT_DIRECTION_LTR else View.LAYOUT_DIRECTION_RTL
            host.layoutDirection = direction
            assertEquals(direction, host.layoutDirection)
            bind(true)
            assertEquals("A layout-direction change refreshes the caption", "Copy", copy.contentDescription?.toString())

            val parent = host.parent as FrameLayout
            val params = host.layoutParams
            copy.contentDescription = probe
            parent.removeView(host)
            assertFalse(host.isAttachedToWindow)
            parent.addView(host, params)
            assertTrue(host.isAttachedToWindow)
            assertEquals("Attachment reapplies the caption", "Copy", copy.contentDescription?.toString())
            copy.contentDescription = probe
            bind(true)
            assertEquals("The first supplied bind after attachment refreshes the controls", "Copy", copy.contentDescription?.toString())
        }

        select(scenario, host)
        scenario.onActivity {
            assertSame(copy, requireButton(host, "Copy"))
            assertTrue(copy.isEnabled)
            assertEquals("Copy", copy.contentDescription?.toString())
            val dark = NativeControlStyle(NativeReaderTheme.palette(host.context, fixture.reader.appAppearance)).palette
            assertActionInk(copy, dark.content)
            assertTrue(requireButton(host, "Clear").performClick())
            assertFalse(copy.isShown)
            bind(true)
        }
    }

    @Test fun rasterStyleReusesEqualInputsAcrossFrameAndPoseBindsAndRefreshesOnStyleChanges() {
        withHost(false, SheetCellRange(0, 0, 0)) { fixture, _, scenario, host ->
            val original = ThemeSettings(ReadingMode.ORIGINAL)
            fixture.act { it.setAppearance(original) }
            fixture.await { it.effectiveSettings == original && it.sheetFrame != null && !it.sheetsLoading }
            val worksheet = host.worksheet
            fun style() = field(NativeWorksheetView::class.java, worksheet, "style") as NativeWorksheetView.Style
            fun expectedStyle(settings: ThemeSettings, scaledDensity: Float): NativeWorksheetView.Style {
                val colors = DocumentColors.palette(settings)
                return NativeWorksheetView.Style(colors.background,
                    ColorUtils.blendARGB(colors.background, colors.foreground, .08f), colors.foreground,
                    ColorUtils.blendARGB(colors.background, colors.foreground, .3f), colors.link, 12f * scaledDensity, 500)
            }
            val zoom = .5f
            val (initialStyle, initialFrame) = onActivityValue(scenario) {
                val reader = fixture.reader
                host.bind(reader, true)
                val initial = style()
                val frame = requireNotNull(reader.sheetFrame)
                assertEquals(expectedStyle(original, host.resources.displayMetrics.scaledDensity), initial)
                assertSame(frame, field(NativeWorksheetView::class.java, worksheet, "frame"))
                repeat(3) {
                    host.bind(reader, true)
                    assertSame("An equal paint input reuses the style", initial, style())
                }
                reader.updateSheetPosition(reader.sheetPosition.copy(zoom = zoom))
                host.bind(reader, true)
                assertSame("A pose change does not rebuild the style", initial, style())
                initial to frame
            }
            fixture.await { reader ->
                val frame = reader.sheetFrame
                frame != null && frame !== initialFrame && frame.viewport.scale != initialFrame.viewport.scale && !reader.sheetsLoading
            }
            scenario.onActivity {
                val reader = fixture.reader
                host.bind(reader, true)
                assertSame("The view receives the newly published frame", requireNotNull(reader.sheetFrame),
                    field(NativeWorksheetView::class.java, worksheet, "frame"))
                assertEquals(zoom, worksheet.currentPosition.zoom, .001f)
                assertSame("A new frame does not rebuild the style", initialStyle, style())

                val dark = ThemeSettings(ReadingMode.ADAPTIVE)
                reader.setAppearance(dark)
                host.bind(reader, true)
                val darkStyle = style()
                val metrics = host.resources.displayMetrics
                val scaledDensity = metrics.scaledDensity
                assertNotSame(initialStyle, darkStyle)
                assertEquals(expectedStyle(dark, scaledDensity), darkStyle)
                try {
                    metrics.scaledDensity = scaledDensity * 1.5f
                    host.bind(reader, true)
                    val largerStyle = style()
                    assertNotSame(darkStyle, largerStyle)
                    assertEquals(expectedStyle(dark, metrics.scaledDensity), largerStyle)
                    host.bind(reader, true)
                    assertSame(largerStyle, style())
                } finally {
                    metrics.scaledDensity = scaledDensity
                    host.bind(reader, true)
                }
                assertEquals(darkStyle, style())
            }
        }
    }

    @Test fun suppliedControlPaletteIsBindLocalAndPreservesSharedPaint() {
        withHost(false, SheetCellRange(0, 0, 0)) { fixture, _, scenario, host ->
            select(scenario, host)
            scenario.onActivity {
                val reader = fixture.reader
                val light = AppAppearance(AppTheme.LIGHT, tint = false)
                reader.updateAppAppearance(light)
                val ordinary = NativeControlStyle(NativeReaderTheme.palette(host.context, light)).palette
                val supplied = ordinary.copy(surface = 0xffe4eee7.toInt(), raised = 0xffcee3d4.toInt(),
                    content = 0xff10291d.toInt(), muted = 0xff4a6255.toInt(), accent = 0xff9b2468.toInt())
                val clear = requireButton(host, "Clear")
                val documentStyle = field(NativeWorksheetView::class.java, host.worksheet, "style")
                val reading = reader.effectiveSettings
                fun assertPaint(expected: ControlPalette) {
                    assertEquals(expected, hostField(host, "controlPalette"))
                    assertEquals("Worksheet foreground receives the complete app palette", expected,
                        field(NativeWorksheetView::class.java, host.worksheet, "appControlPalette"))
                    assertActionInk(clear, expected.content)
                    for (name in listOf("selectionSurface", "status")) {
                        val surface = hostField(host, name) as NativeSurface
                        surfaceMotion(surface).doFrame(Long.MAX_VALUE)
                        assertEquals("Actual shared surface paint uses the supplied fill", expected.raised, surface.paintedFillColor)
                        val range = AllDocAppearance.foregroundBackground(expected, expected.raised).paintedTextSurface
                        assertEquals("Shared foreground grain survives palette sharing", range, surface.paintedTextSurface)
                        assertNotEquals(textSurfaceRange(expected.raised), range)
                    }
                    val selection = hostField(host, "selectionSurface") as NativeSurface
                    val label = hostField(host, "label") as NativeText
                    assertEquals(textSurfaceForeground(selection.paintedTextSurface, expected.content), label.currentTextColor)
                    assertEquals("App chrome colors must not replace document reading colors", reading, reader.effectiveSettings)
                    assertEquals(documentStyle, field(NativeWorksheetView::class.java, host.worksheet, "style"))
                }
                host.bind(reader, true, supplied)
                assertPaint(supplied)
                host.bind(reader, true, supplied)
                assertPaint(supplied)

                reader.updateAppAppearance(AppAppearance(AppTheme.DARK, tint = false))
                val dark = NativeControlStyle(NativeReaderTheme.palette(host.context, reader.appAppearance)).palette
                assertNotEquals(supplied, dark)
                // Clear performs a host-local updateControls; no route/host bind supplies colors here.
                assertTrue(clear.performClick())
                assertPaint(dark)

                reader.updateAppAppearance(light)
                host.bind(reader, true)
                assertPaint(ordinary)
            }
        }
    }

    @Test fun worksheetActionPaintTracksBusyRecoveryAndAdmissionInBothThemes() {
        for (theme in listOf(AppTheme.LIGHT, AppTheme.DARK)) {
            withHost(false, SheetCellRange(0, 0, 0), freezeRows = 1) { fixture, session, scenario, host ->
                fixture.act { it.updateAppAppearance(AppAppearance(theme, tint = false)) }
                scenario.onActivity { host.bind(fixture.reader, true) }
                select(scenario, host)
                val gate = CountDownLatch(1)
                session.readGate = gate
                try {
                    scenario.onActivity {
                        val palette = NativeControlStyle(NativeReaderTheme.palette(host.context, fixture.reader.appAppearance)).palette
                        val copy = requireButton(host, "Copy")
                        assertActionInk(copy, palette.content)
                        assertTrue(copy.performClick())
                        assertFalse(copy.isEnabled)
                        assertFalse("A busy action rejects another read", copy.performClick())
                        assertActionInk(copy, palette.muted)
                        assertActionInk(requireButton(host, "Select text"), palette.muted)
                        assertActionInk(requireButton(host, "Clear"), palette.content)
                    }
                    await { session.reads.size == 1 }
                } finally { gate.countDown() }
                await { onActivity(scenario) { findButton(host, "Retry copy")?.isEnabled == true } }
                scenario.onActivity {
                    val palette = NativeControlStyle(NativeReaderTheme.palette(host.context, fixture.reader.appAppearance)).palette
                    val copy = requireButton(host, "Retry copy")
                    val text = requireButton(host, "Select text")
                    val clear = requireButton(host, "Clear")
                    val freeze = requireButton(host, "Hide frozen panes")
                    val buttons = listOf(copy, text, clear, freeze)
                    buttons.forEach { assertActionInk(it, palette.content) }
                    host.bind(fixture.reader, false)
                    buttons.forEach {
                        assertFalse(it.isEnabled)
                        assertFalse(it.performClick())
                        assertActionInk(it, palette.muted)
                    }
                    host.bind(fixture.reader, true)
                    buttons.forEach { assertTrue(it.isEnabled); assertActionInk(it, palette.content) }
                    assertEquals("State and paint updates must not start another read", 1, session.reads.size)
                    val parent = host.parent as ViewGroup
                    val params = host.layoutParams
                    parent.removeView(host)
                    buttons.forEach { assertFalse("Detached controls reject retained activation", it.performClick()) }
                    parent.addView(host, params)
                    host.bind(fixture.reader, true)
                    buttons.forEach { assertTrue(it.isEnabled); assertActionInk(it, palette.content) }
                    host.dispose()
                    buttons.forEach { assertFalse(it.isEnabled); assertFalse(it.performClick()) }
                    host.bind(fixture.reader, true)
                    buttons.forEach { assertFalse("Disposed controls cannot be revived", it.performClick()) }
                }
            }
        }
    }

    @Test fun worksheetLabelsFollowActualGrainPaintInBothDirectionsAndRetireOnDispose() {
        withHost(false, SheetCellRange(0, 0, 0)) { fixture, session, scenario, host ->
            select(scenario, host)
            session.textAvailable.set(true)
            scenario.onActivity { assertTrue(requireButton(host, "Select text").performClick()) }
            await { onActivity(scenario) { host.findViewById<TextView>(R.id.worksheet_selected_text)?.isShown == true } }
            for ((start, target) in listOf(AppTheme.DARK to AppTheme.LIGHT, AppTheme.LIGHT to AppTheme.DARK)) {
                fixture.act { it.updateAppAppearance(AppAppearance(start, tint = false)) }
                scenario.onActivity { host.bind(fixture.reader, true) }
                val startFill = onActivityValue(scenario) {
                    NativeReaderTheme.palette(host.context, fixture.reader.appAppearance).raised
                }
                fixture.act { it.updateAppAppearance(AppAppearance(target, tint = false)) }
                scenario.onActivity {
                    host.bind(fixture.reader, true)
                    val palette = NativeControlStyle(NativeReaderTheme.palette(host.context, fixture.reader.appAppearance)).palette
                    val selection = hostField(host, "selectionSurface") as NativeSurface
                    val status = hostField(host, "status") as NativeSurface
                    val label = hostField(host, "label") as NativeText
                    val cell = hostField(host, "cell") as NativeText
                    val error = hostField(host, "error") as NativeText
                    val retained = listOf(label, cell, error)
                    val contents = retained.map { it.text.toString() }
                    val samples = ColorTransition(intArrayOf(startFill))
                    samples.retarget(intArrayOf(palette.raised), 0L)
                    for (ms in 0..160 step 8) {
                        samples.frame(ms * 1_000_000L)
                        for ((surface, labels) in listOf(selection to listOf(label, cell), status to listOf(error))) {
                            // Drive real paint callbacks deterministically, independently of the device animation scale.
                            surfaceMotion(surface).snap(samples.color(0), Color.TRANSPARENT, Color.TRANSPARENT)
                            val range = surface.paintedTextSurface
                            assertNotEquals("Foreground grain remains present", textSurfaceRange(surface.paintedFillColor), range)
                            for (text in labels) {
                                assertEquals("Ink must use current paint, not the target fill, at $ms ms",
                                    textSurfaceForeground(range, palette.content), text.currentTextColor)
                                fun worst(ink: Int) = minOf(ColorUtils.calculateContrast(ink, (range ushr 32).toInt()),
                                    ColorUtils.calculateContrast(ink, range.toInt()))
                                assertTrue("Preserve or improve the preferred ink's contrast", worst(text.currentTextColor) >= worst(palette.content))
                                assertNull("The surface owns ink; no competing label clock", field(NativeText::class.java, text, "inkMotion"))
                            }
                        }
                    }
                    assertEquals(contents, retained.map { it.text.toString() })
                    assertSame(label, hostField(host, "label"))
                    assertSame(cell, hostField(host, "cell"))
                    assertSame(error, hostField(host, "error"))
                }
            }
            scenario.onActivity {
                val labels = listOf("label", "cell", "error").map { hostField(host, it) as NativeText }
                val before = labels.map { it.currentTextColor }
                host.dispose()
                for (name in listOf("selectionSurface", "status")) {
                    val surface = hostField(host, name) as NativeSurface
                    surfaceMotion(surface).snap(Color.WHITE, Color.TRANSPARENT, Color.TRANSPARENT)
                    surfaceMotion(surface).snap(Color.BLACK, Color.TRANSPARENT, Color.TRANSPARENT)
                }
                assertEquals("Retired paint callbacks cannot mutate labels", before, labels.map { it.currentTextColor })
            }
        }
    }

    private class TextChanges : TextWatcher {
        val values = mutableListOf<String>()
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { values += s.toString() }
        override fun afterTextChanged(s: Editable?) = Unit
    }

    private fun withHost(large: Boolean, selected: SheetCellRange, initialFailure: String? = null,
        omittedMergeBounds: SheetCellRange? = null, textCapability: Boolean = true, windowedText: Boolean = false,
        freezeRows: Int = 0,
        test: (ReaderPersistenceTest.Fixture, Workbook, ActivityScenario<ReaderTestActivity>, NativeWorksheetHost) -> Unit) {
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            val session = Workbook(selected, omittedMergeBounds, textCapability, windowedText, freezeRows).apply { failure = initialFailure }
            val file = File(fixture.context.root, "toolbar-${UUID.randomUUID()}.xlsx").apply { writeText("fixture") }
            val uri = Uri.fromFile(file)
            val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString()
            val opener: suspend (CopySettings?, CancellationSignal) -> PreparedDocument = { _, signal ->
                signal.throwIfCanceled(); PreparedDocument(hash, file.length(), file.name, session.info.mimeType, session, uri, null)
            }
            fixture.act { reader ->
                ReaderModel::class.java.declaredMethods.single { it.name == "openDocument" }.apply { isAccessible = true }
                    .invoke(reader, uri, null, opener)
            }
            fixture.await { !it.loading && it.sheetMode && it.sheetGeometry != null }
            fixture.act { it.updateSheetPosition(SheetPosition(0, selected.firstColumn * 1000.0, selected.firstRow * 1000.0)) }
            launchReaderTestActivity().use { scenario ->
                lateinit var host: NativeWorksheetHost
                scenario.onActivity { activity ->
                    val configuration = Configuration(activity.resources.configuration).apply { fontScale = if (large) 2f else 1f }
                    host = NativeWorksheetHost(activity.createConfigurationContext(configuration))
                    val density = activity.resources.displayMetrics.density
                    val parent = FrameLayout(activity)
                    parent.addView(host, FrameLayout.LayoutParams((320 * density).toInt(), (360 * density).toInt()))
                    activity.setContentView(parent)
                    host.bind(fixture.reader, true)
                }
                try {
                    await { onActivity(scenario) { host.bind(fixture.reader, true); host.worksheet.isShown && host.worksheet.width > 0 } }
                    test(fixture, session, scenario, host)
                } finally { scenario.onActivity { host.dispose() } }
            }
        }
    }

    private fun select(scenario: ActivityScenario<ReaderTestActivity>, host: NativeWorksheetHost) {
        await { onActivity(scenario) {
            val action = host.worksheet.createAccessibilityNodeInfo().actionList.firstOrNull { it.label == "Select first visible cell" }
            action != null && host.worksheet.performAccessibilityAction(action.id, null)
        } }
    }
    private fun selectionState(host: NativeWorksheetHost): String {
        val node = host.worksheet.createAccessibilityNodeInfo()
        return (if (android.os.Build.VERSION.SDK_INT >= 30) node.stateDescription else node.text)?.toString().orEmpty()
    }
    private fun key(host: NativeWorksheetHost, code: Int, modifiers: Int = 0): Boolean {
        val now = SystemClock.uptimeMillis()
        val handled = host.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, modifiers))
        host.dispatchKeyEvent(KeyEvent(now, now + 1, KeyEvent.ACTION_UP, code, 0, modifiers))
        return handled
    }
    private fun assertButtonGeometry(button: NativeMaterialButtonView, host: View) {
        val bounds = fullBounds(button); val density = host.resources.displayMetrics.density
        assertTrue("${button.label.getText()} target must be at least 48dp", bounds.width() >= 48 * density - 1 && bounds.height() >= 48 * density - 1)
        assertEquals("${button.label.getText()} target must not be clipped", bounds, visibleBounds(button))
        assertTrue("${button.label.getText()} must fit the viewport", contains(fullBounds(host), bounds))
        val paragraph = requireNotNull(button.label.currentParagraph)
        assertTrue(paragraph.lineCount > 0)
        assertEquals(button.label.getText().length, paragraph.getLineEnd(paragraph.lineCount - 1))
        assertTrue(button.label.height >= paragraph.height)
        for (line in 0 until paragraph.lineCount) assertFalse(paragraph.isLineEllipsized(line))
    }
    private fun assertActionInk(button: NativeMaterialButtonView, expected: Int) {
        (field(NativeMaterialButtonView::class.java, button, "colorMotion") as? ViewColorTransition)?.doFrame(Long.MAX_VALUE)
        assertEquals("${button.label.getText()} painted ink must match its final enabled state",
            expected, field(NativeMaterialButtonView::class.java, button, "displayedInk"))
    }
    private fun surfaceMotion(surface: NativeSurface) = field(NativeSurface::class.java, surface, "colorMotion") as ViewColorTransition
    private fun hostField(host: NativeWorksheetHost, name: String) = field(NativeWorksheetHost::class.java, host, name)
    private fun field(type: Class<*>, owner: Any, name: String): Any? =
        type.getDeclaredField(name).apply { isAccessible = true }.get(owner)
    private fun assertTextGeometry(view: TextView, expected: String, singleLine: Boolean = true) {
        assertEquals(expected, view.text.toString())
        assertEquals("Text must not be clipped", fullBounds(view), visibleBounds(view))
        val layout = requireNotNull(view.layout)
        if (singleLine) assertEquals("Text must stay on one line", 1, layout.lineCount)
        assertEquals("Text must retain its last character", expected.length, layout.getLineEnd(layout.lineCount - 1))
        for (line in 0 until layout.lineCount) {
            assertEquals("Text must not be ellipsized", 0, layout.getEllipsisCount(line))
            assertTrue("Line must fit its content area", layout.getLineLeft(line) >= -1f &&
                layout.getLineRight(line) <= view.width - view.totalPaddingLeft - view.totalPaddingRight + 1f)
        }
    }
    private fun fullBounds(view: View): Rect {
        val origin = IntArray(2); view.getLocationOnScreen(origin)
        return Rect(origin[0], origin[1], origin[0] + view.width, origin[1] + view.height)
    }
    private fun visibleBounds(view: View): Rect = Rect().also { assertTrue("View must be visible", view.getGlobalVisibleRect(it)) }
    private fun contains(outer: Rect, inner: Rect) = outer.left <= inner.left && outer.top <= inner.top && outer.right >= inner.right && outer.bottom >= inner.bottom
    private fun assertDisjoint(a: Rect, b: Rect) = assertFalse("Controls must not overlap", Rect.intersects(a, b))
    private fun findButton(view: View, text: String): NativeMaterialButtonView? = all(view).filterIsInstance<NativeMaterialButtonView>().firstOrNull { it.isShown && it.label.getText() == text }
    private fun requireButton(view: View, text: String) = requireNotNull(findButton(view, text)) { "Missing visible button $text" }
    private fun findText(view: View, text: String): TextView? = all(view).filterIsInstance<TextView>().firstOrNull { it.isShown && it.text.toString() == text }
    private fun all(view: View): List<View> = listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap { all(view.getChildAt(it)) } else emptyList()
    private fun onActivity(scenario: ActivityScenario<ReaderTestActivity>, action: (ReaderTestActivity) -> Boolean): Boolean =
        onActivityValue(scenario, action)
    private fun <T> onActivityValue(scenario: ActivityScenario<ReaderTestActivity>, action: (ReaderTestActivity) -> T): T {
        var result: T? = null; scenario.onActivity { result = action(it) }; return result!!
    }
    private fun await(ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (SystemClock.uptimeMillis() < deadline) { if (ready()) return; SystemClock.sleep(25) }
        fail("Worksheet toolbar did not reach the required state")
    }

    private class Workbook(private val selection: SheetCellRange, private val omittedMergeBounds: SheetCellRange? = null,
        textCapability: Boolean = true, windowedText: Boolean = false, freezeRows: Int = 0) : DocumentSession {
        override val info = DocumentInfo("Workbook", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "xlsx", 0,
            textCapability, "STRUCTURED", supportsSheets = true, windowedText = windowedText)
        private val rows = selection.lastRow + 10
        private val columns = selection.lastColumn + 10
        private val sheet = SheetInfo(0, "Toolbar fixture", rows, columns, rows, columns, columns * 1000.0, rows * 1000.0,
            freezeRows = freezeRows)
        val reads = CopyOnWriteArrayList<SheetCellRange>()
        val textAvailable = AtomicBoolean()
        @Volatile var failure: String? = null
        @Volatile var readGate: CountDownLatch? = null
        override fun workbook(signal: CancellationSignal) = WorkbookInfo(listOf(sheet), 0)
        override fun sheetGeometry(index: Int, signal: CancellationSignal) = SheetGeometry(sheet, rowHeight = 1000.0, columnWidth = 1000.0,
            merges = listOf(selection), omittedMergeBounds = omittedMergeBounds)
        override fun renderSheet(viewport: SheetViewport, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
            signal.throwIfCanceled()
            failure?.takeIf { settings.mode != ReadingMode.ORIGINAL }?.let { failure = null; throw IOException(it) }
            return Bitmap.createBitmap(viewport.width, viewport.height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
        }
        override fun sheetText(range: SheetCellRange, signal: CancellationSignal): String {
            reads += range; signal.throwIfCanceled()
            while (readGate?.await(20, TimeUnit.MILLISECONDS) == false) signal.throwIfCanceled()
            if (!textAvailable.get()) throw IOException("Fixture read failure")
            return "\"A \"\"quoted\"\" 😀\nsecond\tline\"\n"
        }
        override fun text(signal: CancellationSignal) = "Cell"
        override fun json(signal: CancellationSignal) = "{}"
        override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap = error("Not a paginated fixture")
        override fun close() = Unit
    }
}
