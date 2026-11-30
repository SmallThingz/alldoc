package app.smallthingz.alldoc.ui

import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.method.PasswordTransformationMethod
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.widget.Scroller
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.editing.MarkdownNewline
import app.smallthingz.alldoc.editing.MarkdownSourceCodec
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeTextField
import smallthingz.ui.components.NativeTextFieldStyle
import smallthingz.ui.controls.ControlPalette

/** Real Editable/InputConnection integration. No providers, files, clipboard, or app launches. */
@RunWith(AndroidJUnit4::class)
class MarkdownHistoryTextFieldTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun localStyleDisablesNativeHistoryInDayAndNight() = onMain {
        for (night in listOf(false, true)) {
            val fixture = Fixture(night)
            assertTrue("The actual editor-local styled context must disable native history", fixture.field.nativeHistoryDisabled)
            val attributes = fixture.field.context.obtainStyledAttributes(null,
                intArrayOf(android.R.attr.allowUndo), android.R.attr.editTextStyle, 0)
            try { assertFalse(attributes.getBoolean(0, true)) } finally { attributes.recycle() }
        }
    }

    @Test fun compositionAndOuterBatchSettleOneActualDeltaWithFinalSelection() = onMain {
        val fixture = Fixture()
        val connection = requireNotNull(fixture.field.onCreateInputConnection(EditorInfo()))
        assertTrue(connection.beginBatchEdit())
        assertTrue(connection.setComposingText("x", 1))
        assertTrue(connection.setComposingText("xy", 0))
        assertEquals("seedxy", fixture.retained)
        assertFalse(fixture.field.historySettled)
        assertFalse(fixture.history.canUndo)
        assertTrue(fixture.field.onTextContextMenuItem(android.R.id.undo))
        assertEquals("seedxy", fixture.retained)

        // A false return is valid at the outer boundary; do not interpret it as a still-open batch.
        connection.endBatchEdit()
        assertFalse(fixture.field.historySettled)
        assertTrue(connection.finishComposingText())
        assertTrue(fixture.field.historySettled)
        assertEquals(1, fixture.history.groupCount)
        assertEquals(fixture.field.selectionStart, fixture.lastMutation!!.afterSelection.start)
        assertEquals(fixture.field.selectionEnd, fixture.lastMutation!!.afterSelection.end)
        assertEquals("", fixture.lastMutation!!.removed)
        assertEquals("xy", fixture.lastMutation!!.inserted)
        assertTrue(fixture.field.onTextContextMenuItem(android.R.id.undo))
        assertEquals("seed", fixture.retained)
    }

    @Test fun separatelyTypedSelectionReplacementRestoresWholePhraseAndSelection() = onMain {
        for (reversed in listOf(false, true)) {
            val fixture = Fixture()
            fixture.admit("selected-word-$reversed", "Color amber stays.")
            val field = fixture.field
            val editable = field.text
            val connection = requireNotNull(field.onCreateInputConnection(EditorInfo()))
            val originalStart = if (reversed) 11 else 6
            val originalEnd = if (reversed) 6 else 11
            assertTrue(connection.setSelection(originalStart, originalEnd))
            assertEquals(originalStart, field.selectionStart)
            assertEquals(originalEnd, field.selectionEnd)
            for (character in "violet") assertTrue(connection.commitText(character.toString(), 1))
            assertTrue(field.historySettled)
            assertEquals("Color violet stays.", fixture.retained)
            assertEquals("Color violet stays.", field.text.toString())
            assertEquals(12, field.selectionStart); assertEquals(12, field.selectionEnd)
            assertEquals(1, fixture.history.groupCount)
            assertTrue(field.onTextContextMenuItem(android.R.id.undo))
            assertEquals("Color amber stays.", fixture.retained)
            assertEquals("Color amber stays.", field.text.toString())
            assertEquals(originalStart, field.selectionStart)
            assertEquals(originalEnd, field.selectionEnd)
            assertFalse(fixture.history.canUndo); assertTrue(fixture.history.canRedo)
            assertTrue(field.onTextContextMenuItem(android.R.id.redo))
            assertEquals("Color violet stays.", fixture.retained)
            assertEquals("Color violet stays.", field.text.toString())
            assertEquals(12, field.selectionStart); assertEquals(12, field.selectionEnd)
            assertTrue(fixture.history.canUndo); assertFalse(fixture.history.canRedo)
            assertSame(editable, field.text)
            assertTrue(fixture.invalidations.isEmpty())
        }
    }

    @Test fun hardwareKeySelectionReplacementKeepsOperationEntrySelection() = onMain {
        for (reversed in listOf(false, true)) {
            val fixture = Fixture()
            fixture.admit("key-selected-word-$reversed", "Color amber stays.")
            val field = fixture.field
            val editable = field.text
            val originalStart = if (reversed) 11 else 6
            val originalEnd = if (reversed) 6 else 11
            field.setSelection(originalStart, originalEnd)
            assertEquals(originalStart, field.selectionStart)
            assertEquals(originalEnd, field.selectionEnd)
            val keys = intArrayOf(KeyEvent.KEYCODE_V, KeyEvent.KEYCODE_I, KeyEvent.KEYCODE_O,
                KeyEvent.KEYCODE_L, KeyEvent.KEYCODE_E, KeyEvent.KEYCODE_T)
            for ((index, keyCode) in keys.withIndex()) {
                val down = KeyEvent(KeyEvent.ACTION_DOWN, keyCode)
                assertEquals("violet"[index].code, down.unicodeChar)
                assertTrue(field.onKeyDown(keyCode, down))
                if (index == 0) {
                    val first = requireNotNull(fixture.lastMutation)
                    assertEquals(originalStart, first.beforeSelection.start)
                    assertEquals(originalEnd, first.beforeSelection.end)
                    assertEquals("amber", first.removed)
                    assertEquals("v", first.inserted)
                }
                field.onKeyUp(keyCode, KeyEvent.changeAction(down, KeyEvent.ACTION_UP))
            }
            assertTrue(field.historySettled)
            assertEquals("Color violet stays.", fixture.retained)
            assertEquals("Color violet stays.", field.text.toString())
            assertEquals(12, field.selectionStart); assertEquals(12, field.selectionEnd)
            assertEquals(1, fixture.history.groupCount)
            assertTrue(field.onTextContextMenuItem(android.R.id.undo))
            assertEquals("Color amber stays.", fixture.retained)
            assertEquals("Color amber stays.", field.text.toString())
            assertEquals(originalStart, field.selectionStart)
            assertEquals(originalEnd, field.selectionEnd)
            assertFalse(fixture.history.canUndo); assertTrue(fixture.history.canRedo)
            assertTrue(field.onTextContextMenuItem(android.R.id.redo))
            assertEquals("Color violet stays.", fixture.retained)
            assertEquals("Color violet stays.", field.text.toString())
            assertEquals(12, field.selectionStart); assertEquals(12, field.selectionEnd)
            assertTrue(fixture.history.canUndo); assertFalse(fixture.history.canRedo)
            assertSame(editable, field.text)
            assertTrue(fixture.invalidations.isEmpty())
        }
    }

    @Test fun bulkCompositionAndCaretBoundaryKeepReplacementSeparateFromLaterTyping() = onMain {
        for (mode in listOf("bulk", "composition", "caret")) {
            val fixture = Fixture()
            fixture.admit("isolated-$mode", "Color amber stays.")
            val field = fixture.field
            val connection = requireNotNull(field.onCreateInputConnection(EditorInfo()))
            assertTrue(connection.setSelection(11, 6))
            when (mode) {
                "bulk" -> assertTrue(connection.commitText("vio", 1)) // Multi-codepoint IME input, not clipboard evidence.
                "composition" -> {
                    assertTrue(connection.setComposingText("v", 1))
                    assertTrue(connection.finishComposingText())
                }
                else -> {
                    assertTrue(connection.commitText("v", 1))
                    assertTrue(connection.setSelection(7, 7)) // An explicit caret command is a real boundary.
                }
            }
            val tail = if (mode == "bulk") "let" else "iolet"
            for (character in tail) assertTrue(connection.commitText(character.toString(), 1))
            assertTrue(field.historySettled)
            assertEquals("Color violet stays.", fixture.retained)
            assertEquals(2, fixture.history.groupCount)
            assertTrue(field.onTextContextMenuItem(android.R.id.undo))
            val firstReplacement = if (mode == "bulk") "Color vio stays." else "Color v stays."
            assertEquals(firstReplacement, fixture.retained)
            assertEquals(firstReplacement, field.text.toString())
            val firstCaret = if (mode == "bulk") 9 else 7
            assertEquals(firstCaret, field.selectionStart); assertEquals(firstCaret, field.selectionEnd)
            assertTrue(field.onTextContextMenuItem(android.R.id.undo))
            assertEquals("Color amber stays.", fixture.retained)
            assertEquals("Color amber stays.", field.text.toString())
            assertEquals(11, field.selectionStart); assertEquals(6, field.selectionEnd)
            assertFalse(fixture.history.canUndo)
            assertTrue(fixture.invalidations.isEmpty())
        }
    }

    @Test fun disabledAndRetiredConnectionsCannotStartAnotherReplacement() = onMain {
        val fixture = Fixture()
        val retired = requireNotNull(fixture.field.onCreateInputConnection(EditorInfo()))
        fixture.field.isEnabled = false
        assertFalse(retired.commitText("wrong", 1))
        assertFalse(retired.deleteSurroundingText(1, 0))
        assertEquals("seed", fixture.retained)
        fixture.field.isEnabled = true
        fixture.admit("next", "other")
        assertFalse(retired.commitText("wrong", 1))
        assertFalse(retired.setSelection(0, 0))
        assertEquals("other", fixture.retained)
        assertEquals("other", fixture.field.text.toString())
        assertTrue(requireNotNull(fixture.field.onCreateInputConnection(EditorInfo())).commitText("Z", 1))
        assertEquals("otherZ", fixture.retained)
    }

    @Test fun historyCallbackFailureCannotBlockAcceptedTextPublication() = onMain {
        val fixture = Fixture()
        val connection = requireNotNull(fixture.field.onCreateInputConnection(EditorInfo()))
        fixture.field.onMutationSettled = { _, _ -> throw IllegalStateException("owned history fixture failure") }
        assertTrue(connection.commitText("R", 1))
        assertEquals("seedR", fixture.field.text.toString())
        assertEquals("seedR", fixture.retained)
        assertTrue(fixture.invalidations.any { "owned history fixture failure" in it })
    }

    @Test fun currentSdkTextOverloadsKeepTheSameAcceptedMutationObserver() = onMain {
        val fixture = Fixture()
        val connection = requireNotNull(fixture.field.onCreateInputConnection(EditorInfo()))
        if (Build.VERSION.SDK_INT >= 33) {
            assertTrue(connection.commitText("x", 1, null))
            assertEquals("seedx", fixture.retained)
            assertTrue(connection.setComposingText("y", 1, null))
            assertFalse(fixture.field.historySettled)
            assertTrue(connection.finishComposingText())
            assertTrue(fixture.field.historySettled)
        }
        if (Build.VERSION.SDK_INT >= 34) {
            assertTrue(connection.replaceText(0, 4, "root", 1, null))
            assertTrue(fixture.retained.startsWith("root"))
            assertEquals(fixture.field.selectionStart, fixture.lastMutation!!.afterSelection.start)
            assertTrue(fixture.field.historySettled)
        }
    }

    @Test fun accessibilityReplacementKeepsTheAcceptedBufferAndFreshInputUsable() = onMain {
        val fixture = Fixture()
        val originalBuffer = fixture.field.text
        val previous = requireNotNull(fixture.field.onCreateInputConnection(EditorInfo()))
        val arguments = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "accessible\r\nvalue")
        }
        assertTrue(fixture.field.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments))
        assertSame(originalBuffer, fixture.field.text)
        assertEquals("accessible\nvalue", fixture.retained)
        assertTrue(fixture.field.historySettled)
        assertTrue(fixture.history.canUndo)

        val current = requireNotNull(fixture.field.onCreateInputConnection(EditorInfo()))
        assertFalse(previous.commitText("stale", 1))
        assertTrue(current.commitText("Z", 1))
        assertEquals("accessible\nvalueZ", fixture.retained)
        assertTrue(fixture.field.onTextContextMenuItem(android.R.id.undo))
        assertEquals("accessible\nvalue", fixture.retained)
        assertTrue(fixture.field.onTextContextMenuItem(android.R.id.undo))
        assertEquals("seed", fixture.retained)
    }

    @Test fun admissionAndReconnectDrainOnlyTheirOldAcceptedBatches() = onMain {
        val fixture = Fixture()
        val originalBuffer = fixture.field.text
        val old = requireNotNull(fixture.field.onCreateInputConnection(EditorInfo()))
        assertTrue(old.beginBatchEdit())
        assertTrue(old.beginBatchEdit())
        val endsBeforeAdmission = fixture.field.endCalls
        val signalsBeforeAdmission = fixture.field.batchEndSignals
        fixture.admit("next", "other")
        assertEquals(endsBeforeAdmission + 2, fixture.field.endCalls)
        assertTrue(fixture.field.batchEndSignals > signalsBeforeAdmission)
        assertTrue(fixture.field.endedBuffers.takeLast(2).all { it === originalBuffer })
        val endsAfterAdmission = fixture.field.endCalls
        assertFalse(old.endBatchEdit())
        old.closeConnection()
        assertEquals(endsAfterAdmission, fixture.field.endCalls)

        val currentBuffer = fixture.field.text
        val oldConnection = requireNotNull(fixture.field.onCreateInputConnection(EditorInfo()))
        assertTrue(oldConnection.beginBatchEdit())
        assertTrue(oldConnection.beginBatchEdit())
        val endsBeforeReconnect = fixture.field.endCalls
        val current = requireNotNull(fixture.field.onCreateInputConnection(EditorInfo()))
        assertEquals(endsBeforeReconnect + 2, fixture.field.endCalls)
        assertTrue(fixture.field.endedBuffers.takeLast(2).all { it === currentBuffer })
        assertFalse(oldConnection.endBatchEdit())
        oldConnection.closeConnection()
        assertEquals(endsBeforeReconnect + 2, fixture.field.endCalls)
        assertTrue(current.commitText("Z", 1))
        assertEquals("otherZ", fixture.retained)
        assertTrue(fixture.field.historySettled)
        assertTrue(fixture.history.canUndo)
    }

    @Test fun recoverableBatchFailureRefusesPublicLifecycleAndBindingWithoutRetry() = onMain {
        for (entry in listOf("connect", "bind", "detach", "end", "close")) {
            val fixture = Fixture()
            val originalBuffer = fixture.field.text
            val connection = requireNotNull(fixture.field.onCreateInputConnection(EditorInfo()))
            assertTrue(connection.beginBatchEdit())
            val failure = IllegalStateException("owned endBatchEdit fixture failure")
            fixture.field.endFailure = failure
            val endsBefore = fixture.field.endCalls
            val connectionsBefore = fixture.field.returnedConnections
            val originalNotice = fixture.field.onHistoryInvalidated
            fixture.field.onHistoryInvalidated = { token, message ->
                assertFalse(fixture.field.inputBindingAvailable)
                assertSame(failure, fixture.field.inputBindingFailure)
                assertFalse(fixture.field.bindSession(fixture.owner.draftId, fixture.owner.admission))
                assertNull(fixture.field.onCreateInputConnection(EditorInfo()))
                originalNotice?.invoke(token, message)
            }
            var replacementRan = false
            when (entry) {
                "connect" -> assertNull(fixture.field.onCreateInputConnection(EditorInfo()))
                "bind" -> assertFalse(fixture.field.withHistoryBinding { replacementRan = true; fixture.field.setText("wrong") })
                "detach" -> { fixture.field.dispatchDetachForFixture(); assertTrue(fixture.field.detachReturned) }
                "end" -> assertFalse(connection.endBatchEdit())
                "close" -> connection.closeConnection()
            }
            assertFalse(replacementRan)
            assertFalse(fixture.field.inputBindingAvailable)
            assertSame(failure, fixture.field.inputBindingFailure)
            assertSame(originalBuffer, fixture.field.text)
            assertEquals("seed", fixture.retained)
            assertEquals(endsBefore + 1, fixture.field.endCalls)
            assertEquals(1, fixture.invalidations.count { "cleanup outcome is unknown" in it })
            fixture.field.isEnabled = true
            assertFalse(fixture.field.isEnabled)
            assertFalse(fixture.field.historySettled)
            assertFalse(fixture.field.onKeyDown(KeyEvent.KEYCODE_A, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
            assertFalse(fixture.field.onKeyShortcut(KeyEvent.KEYCODE_A,
                KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 0, KeyEvent.META_CTRL_ON)))
            assertFalse(fixture.field.onTextContextMenuItem(android.R.id.selectAll))
            assertFalse(fixture.field.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "wrong") }))
            assertFalse(fixture.field.withHistoryBinding { replacementRan = true })
            assertFalse(fixture.field.bindSession("other", fixture.owner.admission + 1L))
            assertFalse(replacementRan)
            assertFalse(connection.endBatchEdit())
            connection.closeConnection()
            assertFalse(connection.commitText("wrong", 1))
            assertNull(fixture.field.onCreateInputConnection(EditorInfo()))
            fixture.field.dispatchDetachForFixture()
            assertTrue(fixture.field.detachReturned)
            assertEquals(connectionsBefore, fixture.field.returnedConnections)
            assertEquals(endsBefore + 1, fixture.field.endCalls)
            assertEquals("seed", fixture.field.text.toString())
            assertEquals("seed", fixture.retained)
        }
    }

    @Test fun fatalBatchErrorsStillEscapeThePublicConnectionCallback() = onMain {
        for (failure in listOf(OutOfMemoryError("owned fixture error"), ThreadDeath())) {
            val fixture = Fixture()
            val originalBuffer = fixture.field.text
            val connection = requireNotNull(fixture.field.onCreateInputConnection(EditorInfo()))
            assertTrue(connection.beginBatchEdit())
            fixture.field.endFailure = failure
            try {
                fixture.field.onCreateInputConnection(EditorInfo())
                fail("Fatal errors must not become an ordinary refusal")
            } catch (observed: Error) { assertSame(failure, observed) }
            assertSame(originalBuffer, fixture.field.text)
            assertEquals("seed", fixture.retained)
        }
    }

    @Test fun focusedMiddleLineRemainsWholeInOneLineViewportWithoutChangingDraftOrHistory() = onMain {
        val value = "before\ncurrent marker\ntrailing content\n"
        val offset = value.indexOf("marker") + 3
        for (twoArguments in listOf(false, true)) {
            if (twoArguments && Build.VERSION.SDK_INT < 34) continue
            val fixture = Fixture()
            fixture.admit("viewport", value)
            val field = fixture.field
            layoutForReveal(field, offset)
            val originalBuffer = field.text
            val version = fixture.version
            val groups = fixture.history.groupCount
            val lineBounds = Rect().also { field.layout.getLineBounds(field.layout.getLineForOffset(offset), it) }
            assertTrue("The active line must have following content", field.layout.height > lineBounds.bottom)
            assertEquals(lineBounds.height(), field.height - field.extendedPaddingTop - field.extendedPaddingBottom)
            for (startY in listOf(0, lineBounds.top + maxOf(1, lineBounds.height() / 4))) {
                // The second seed also covers a native slack target that is already clipped.
                field.scrollTo(0, startY)
                assertEquals(startY, field.scrollY)
                if (twoArguments) field.bringPointIntoView(offset, false) else field.bringPointIntoView(offset)
                assertWholeLineVisible(field, offset)
                assertSame(originalBuffer, field.text)
                assertEquals(value, fixture.retained)
                assertEquals(value, field.text.toString())
                assertEquals(offset, field.selectionStart)
                assertEquals(offset, field.selectionEnd)
                assertEquals(version, fixture.version)
                assertEquals(groups, fixture.history.groupCount)
                assertTrue(field.historySettled)
            }
            // A subsequent deliberate user/container scroll must not inherit the reveal scope.
            field.scrollTo(17, lineBounds.top + 1)
            assertEquals(17, field.scrollX)
            assertEquals(lineBounds.top + 1, field.scrollY)
        }
    }

    @Test fun horizontalRevealKeepsNativeXWhileTheFittingLineRemainsWhole() = onMain {
        val value = "before\n" + "long marker ".repeat(24) + "\ntrailing\n"
        val offset = value.indexOf("\ntrailing") - 1
        val fixture = Fixture()
        fixture.admit("horizontal", value)
        val peer = fixture.nativePeer(value)
        layoutForReveal(fixture.field, offset, horizontal = true)
        layoutForReveal(peer, offset, horizontal = true)
        fixture.field.scrollTo(0, 0)
        peer.scrollTo(0, 0)
        fixture.field.bringPointIntoView(offset)
        peer.bringPointIntoView(offset)
        assertTrue("This case must actually reveal a distant horizontal point", peer.scrollX > 0)
        assertEquals(peer.scrollX, fixture.field.scrollX)
        assertWholeLineVisible(fixture.field, offset)
    }

    @Test fun oversizedAndIneligibleRevealsKeepNativeScrolling() = onMain {
        val value = "before\ncurrent marker\ntrailing content\n"
        val offset = value.indexOf("marker") + 3
        for (mode in listOf("oversized", "unfocused", "other offset", "pending layout", "transformed", "scroller", "retired", "center gravity")) {
            val fixture = Fixture()
            fixture.admit("native-$mode", value)
            val field = fixture.field
            val peer = fixture.nativePeer(value)
            layoutForReveal(field, offset, shorten = mode == "oversized")
            layoutForReveal(peer, offset, shorten = mode == "oversized")
            val scroller = Scroller(field.context)
            val peerScroller = Scroller(peer.context)
            when (mode) {
                "unfocused" -> {
                    field.isFocusable = false; peer.isFocusable = false
                    field.clearFocus(); peer.clearFocus()
                    assertFalse(field.isFocused); assertFalse(peer.isFocused)
                }
                "pending layout" -> { field.requestLayout(); peer.requestLayout() }
                "transformed" -> {
                    field.transformationMethod = PasswordTransformationMethod.getInstance()
                    peer.transformationMethod = PasswordTransformationMethod.getInstance()
                    layoutAtCurrentSize(field); layoutAtCurrentSize(peer)
                }
                "scroller" -> { field.setScroller(scroller); peer.setScroller(peerScroller) }
                "retired" -> assertTrue(field.bindSession(null, 0L))
                "center gravity" -> {
                    field.gravity = Gravity.CENTER_VERTICAL or Gravity.START
                    peer.gravity = Gravity.CENTER_VERTICAL or Gravity.START
                    layoutAtCurrentSize(field); layoutAtCurrentSize(peer)
                }
            }
            val revealOffset = if (mode == "other offset") value.indexOf("current") else offset
            val line = field.layout.getLineForOffset(revealOffset)
            val seedY = field.layout.getLineTop(line) + 1
            field.scrollTo(0, seedY)
            peer.scrollTo(0, seedY)
            val editable = field.text
            val changed = field.bringPointIntoView(revealOffset)
            val nativeChanged = peer.bringPointIntoView(revealOffset)
            assertEquals(mode, nativeChanged, changed)
            assertEquals(mode, peer.scrollX, field.scrollX)
            assertEquals(mode, peer.scrollY, field.scrollY)
            if (mode == "scroller") {
                assertEquals(peerScroller.startY, scroller.startY)
                assertEquals(peerScroller.finalY, scroller.finalY)
            }
            assertSame(editable, field.text)
            assertEquals(value, field.text.toString())
            assertEquals(offset, field.selectionStart)
            assertEquals(offset, field.selectionEnd)
            assertEquals(value, fixture.retained)
            assertEquals(0L, fixture.version)
        }
    }

    private fun layoutForReveal(field: NativeTextField, offset: Int, horizontal: Boolean = false, shorten: Boolean = false) {
        field.gravity = Gravity.TOP or Gravity.START
        field.setHorizontallyScrolling(horizontal)
        field.setSelection(offset)
        val width = 480
        val initialHeight = field.lineHeight * 8 + field.compoundPaddingTop + field.compoundPaddingBottom
        field.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(initialHeight, View.MeasureSpec.EXACTLY))
        field.layout(0, 0, width, initialHeight)
        val line = field.layout.getLineForOffset(offset)
        val bounds = Rect().also { field.layout.getLineBounds(line, it) }
        val viewport = if (shorten) maxOf(1, bounds.height() / 2) else bounds.height()
        val height = viewport + field.extendedPaddingTop + field.extendedPaddingBottom
        field.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        field.layout(0, 0, width, height)
        assertTrue(field.requestFocus())
        assertTrue(field.isFocused)
        assertFalse(field.isLayoutRequested)
        assertSame(field.text, field.layout.text)
        assertEquals(viewport, field.height - field.extendedPaddingTop - field.extendedPaddingBottom)
    }

    private fun layoutAtCurrentSize(field: NativeTextField) {
        field.measure(View.MeasureSpec.makeMeasureSpec(field.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(field.height, View.MeasureSpec.EXACTLY))
        field.layout(0, 0, field.measuredWidth, field.measuredHeight)
        assertFalse(field.isLayoutRequested)
    }

    private fun assertWholeLineVisible(field: NativeTextField, offset: Int) {
        val actual = Rect().also { field.layout.getLineBounds(field.layout.getLineForOffset(offset), it) }
        actual.offset(0, field.extendedPaddingTop - field.scrollY)
        assertTrue("The line top $actual must remain inside the text viewport", actual.top >= field.extendedPaddingTop)
        assertTrue("The line bottom $actual must remain inside the text viewport",
            actual.bottom <= field.height - field.extendedPaddingBottom)
    }

    private fun onMain(block: () -> Unit) = instrumentation.runOnMainSync { block() }

    private class Fixture(night: Boolean = false) {
        private val app = InstrumentationRegistry.getInstrumentation().targetContext
        private val configuration = Configuration(app.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        }
        private val context = ContextThemeWrapper(app.createConfigurationContext(configuration), R.style.Theme_AllDoc)
        private val palette = ControlPalette(Color.BLACK, Color.DKGRAY, Color.WHITE, Color.LTGRAY,
            Color.CYAN, Color.BLACK, Color.BLUE, Color.GRAY)
        val field = CountingField(context, palette).apply {
            setSingleLine(false)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val history = MarkdownEditHistory()
        var owner = MarkdownEditHistory.Owner("initial", 1L)
        var version = 0L
        var retained = "seed"
        var lastMutation: MarkdownHistoryTextField.Mutation? = null
        val invalidations = mutableListOf<String>()
        val rejections = mutableListOf<String>()
        private var restoring = false
        private data class Anchor(val owner: MarkdownEditHistory.Owner, val version: Long, val length: Int)

        init {
            field.filters = arrayOf(MarkdownSourceInputFilter({ MarkdownSourceCodec(false, MarkdownNewline.LF) }) { rejections += it })
            field.onMutationStart = { Anchor(owner, version, retained.length) }
            field.onMutationSettled = { token, mutation ->
                val anchor = token as Anchor
                assertEquals(owner, anchor.owner)
                assertEquals(anchor.length, mutation.beforeLength)
                lastMutation = mutation
                history.recordAccepted(MarkdownEditHistory.AcceptedEdit(owner, anchor.version, version,
                    mutation.beforeLength, mutation.start, mutation.removed, mutation.inserted,
                    MarkdownEditHistory.Selection(mutation.beforeSelection.start, mutation.beforeSelection.end),
                    MarkdownEditHistory.Selection(mutation.afterSelection.start, mutation.afterSelection.end),
                    MarkdownEditHistory.Merge.valueOf(mutation.mergeHint.name)))
            }
            field.onBoundary = history::boundary
            field.onHistoryInvalidated = { _, message ->
                invalidations += message
                history.reset(owner, version, retained.length)
            }
            field.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    val accepted = s.toString()
                    if (!restoring && retained != accepted) { retained = accepted; version++ }
                }
            })
            field.onHistoryCommand = { redo ->
                val ticket = requireNotNull(history.prepareReplay(owner, version, retained,
                    if (redo) MarkdownEditHistory.Direction.REDO else MarkdownEditHistory.Direction.UNDO))
                assertTrue(field.withHistoryReplay {
                    field.text!!.replace(ticket.start, ticket.start + ticket.removed.length, ticket.inserted)
                    assertEquals(retained, field.text.toString())
                    val proof = requireNotNull(history.validateReplayResult(ticket, owner, version, retained))
                    field.setSelection(ticket.selection.start, ticket.selection.end)
                    assertTrue(history.completeReplay(ticket, owner, version, retained,
                        MarkdownEditHistory.Selection(field.selectionStart, field.selectionEnd), proof))
                })
            }
            restore("seed")
        }

        fun nativePeer(value: String) = NativeTextField(field.context, palette, NativeTextFieldStyle()).apply {
            setSingleLine(false)
            inputType = field.inputType
            setText(value)
        }

        fun admit(id: String, text: String) {
            owner = MarkdownEditHistory.Owner(id, owner.admission + 1L)
            version = 0L
            restore(text)
        }

        private fun restore(value: String) {
            restoring = true
            try {
                assertTrue(field.bindSession(owner.draftId, owner.admission))
                assertTrue(field.withHistoryBinding { field.setText(value); field.setSelection(value.length) })
                retained = value
                history.reset(owner, version, value.length)
            } finally { restoring = false }
        }
    }

    private class CountingField(context: android.content.Context, palette: ControlPalette) :
        MarkdownHistoryTextField(context, palette, NativeTextFieldStyle()) {
        private var initialized = false
        var endCalls = 0
        var batchEndSignals = 0
        var returnedConnections = 0
        var detachReturned = false
        var endFailure: Throwable? = null
        val endedBuffers = mutableListOf<Editable?>()
        init { initialized = true }

        override fun endBatchEdit() {
            if (initialized) {
                endCalls++
                endedBuffers += text
                endFailure?.let { throw it }
            }
            super.endBatchEdit()
        }

        override fun onEndBatchEdit() {
            super.onEndBatchEdit()
            if (initialized) batchEndSignals++
        }

        override fun onCreateInputConnection(outAttrs: EditorInfo): android.view.inputmethod.InputConnection? =
            super.onCreateInputConnection(outAttrs).also { if (initialized && it != null) returnedConnections++ }

        fun dispatchDetachForFixture() {
            super.onDetachedFromWindow()
            detachReturned = true
        }
    }
}
