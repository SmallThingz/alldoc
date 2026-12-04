package app.smallthingz.alldoc.ui

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.DrawableWrapper
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.NoCopySpan
import android.text.Spannable
import android.text.Spanned
import android.text.SpanWatcher
import android.text.Selection as TextSelection
import android.text.InputType
import android.text.TextWatcher
import android.text.method.PasswordTransformationMethod
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.KeyEvent
import android.view.PixelCopy
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.FrameLayout
import android.widget.Scroller
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.editing.MarkdownNewline
import app.smallthingz.alldoc.editing.MarkdownSourceCodec
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppTheme
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.R as UiR
import smallthingz.ui.alldoc.AllDocApi28MarkdownCaret
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.components.NativeGrainPreset
import smallthingz.ui.components.NativeTextField
import smallthingz.ui.components.NativeTextFieldStyle
import smallthingz.ui.controls.ControlPalette
import smallthingz.ui.graphics.NoiseDrawable
import smallthingz.ui.graphics.NoiseTexture
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.abs

/** Real Editable, InputConnection and caret integration in local component fixtures. */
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

    @Test fun firstAttachedReversedSelectionRetainsOrderedEndpointsThroughHistory() {
        val original = "alpha beta\n"
        val edited = "alpha amber\n"
        launchReaderTestActivity().use { scenario ->
            lateinit var fixture: Fixture
            scenario.onActivity { activity ->
                fixture = Fixture(windowContext = activity)
                fixture.admit("ordered-selection", original)
                fixture.field.showSoftInputOnFocus = false
                activity.setContentView(FrameLayout(activity).apply {
                    addView(fixture.field, FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
                })
                assertTrue(fixture.field.requestFocus())
            }
            assertTrue("The field must be attached, laid out and focused before its first range",
                awaitCaretFocus(scenario, fixture.field))
            scenario.onActivity {
                val field = fixture.field
                val editable = field.text
                val owner = fixture.owner
                val version = fixture.version
                assertEquals(original, field.text.toString())
                assertTrue(field.historySettled)
                assertFalse(fixture.history.canUndo)
                assertFalse(fixture.history.canRedo)

                field.setSelection(10, 6)
                assertEquals("Ordered selection before opening the input connection",
                    10 to 6, field.selectionStart to field.selectionEnd)
                assertEquals(original, fixture.retained)
                assertEquals(version, fixture.version)
                assertNull(fixture.lastMutation)
                field.setSelection(10, 6)
                assertEquals(10 to 6, field.selectionStart to field.selectionEnd)

                val connection = requireNotNull(field.onCreateInputConnection(EditorInfo()))
                assertEquals("Ordered selection before the accepted replacement",
                    10 to 6, field.selectionStart to field.selectionEnd)
                assertTrue(connection.commitText("amber", 1))
                assertTrue(field.historySettled)
                assertEquals(edited, fixture.retained)
                assertEquals(edited, field.text.toString())
                val mutation = requireNotNull(fixture.lastMutation)
                assertEquals(MarkdownHistoryTextField.Selection(10, 6), mutation.beforeSelection)
                assertEquals("beta", mutation.removed)
                assertEquals("amber", mutation.inserted)
                assertEquals(1, fixture.history.groupCount)

                assertTrue(field.onTextContextMenuItem(android.R.id.undo))
                assertEquals(original, fixture.retained)
                assertEquals(original, field.text.toString())
                assertEquals(10 to 6, field.selectionStart to field.selectionEnd)
                assertEquals(owner, fixture.owner)
                assertTrue(field.onTextContextMenuItem(android.R.id.redo))
                assertEquals(edited, fixture.retained)
                assertEquals(11 to 11, field.selectionStart to field.selectionEnd)

                field.setSelection(6, 10)
                assertEquals(6 to 10, field.selectionStart to field.selectionEnd)
                field.setSelection(6)
                assertEquals(6 to 6, field.selectionStart to field.selectionEnd)
                assertSame(editable, field.text)
                assertTrue(fixture.invalidations.isEmpty())

                fixture.admit("next-ordered-owner", original)
                assertNotEquals(owner, fixture.owner)
                assertFalse(connection.commitText("retired", 1))
                assertEquals(original, fixture.retained)
                field.setSelection(10, 6)
                assertEquals(10 to 6, field.selectionStart to field.selectionEnd)
                assertTrue(field.historySettled)
                assertFalse(fixture.history.canUndo)
                assertTrue(fixture.invalidations.isEmpty())
            }
        }
    }

    @Test fun reversedSelectionRepairPublishesOnlyItsFinalOrderedEndpoints() = onMain {
        val fixture = Fixture()
        fixture.admit("selection-notifications", "alpha beta\n")
        val field = fixture.field
        val boundaries = mutableListOf<Pair<Int, Int>>()
        val originalBoundary = field.onBoundary
        field.onBoundary = {
            boundaries += field.selectionStart to field.selectionEnd
            originalBoundary?.invoke()
        }
        withSelectionSwap(field) {
            field.setSelection(10, 6)
            assertEquals(10 to 6, field.selectionStart to field.selectionEnd)
            assertEquals(listOf(10 to 6), boundaries)
            field.setSelection(10, 6)
            assertEquals(listOf(10 to 6), boundaries)
            field.setSelection(6, 10)
            assertEquals(6 to 10, field.selectionStart to field.selectionEnd)
            field.setSelection(6)
            assertEquals(6 to 6, field.selectionStart to field.selectionEnd)
            assertEquals(listOf(10 to 6, 6 to 10, 6 to 6), boundaries)
        }
        assertNull(fixture.lastMutation)
        assertEquals(0L, fixture.version)
        assertTrue(fixture.field.historySettled)
        assertTrue(fixture.invalidations.isEmpty())
    }

    @Test fun newerPublicSelectionRequestsSupersedeAnInFlightReversedRequest() = onMain {
        for ((start, end) in listOf(4 to 4, 6 to 10, 9 to 3)) {
            val fixture = Fixture()
            fixture.admit("nested-selection-$start-$end", "alpha beta\n")
            val field = fixture.field
            withSelectionSwap(field, onSwap = {
                if (start == end) field.setSelection(start) else field.setSelection(start, end)
            }) {
                field.setSelection(10, 6)
                assertEquals(start to end, field.selectionStart to field.selectionEnd)
            }
            assertEquals("alpha beta\n", fixture.retained)
            assertNull(fixture.lastMutation)
            assertTrue(fixture.invalidations.isEmpty())
        }
    }

    @Test fun laterBoundarySelectionRequestsAndRawSpanWritesRemainLast() = onMain {
        for (request in listOf("one", "two", "raw")) {
            val fixture = Fixture()
            fixture.admit("boundary-selection-$request", "alpha beta\n")
            val field = fixture.field
            val originalBoundary = field.onBoundary
            var changed = false
            var published: Pair<Int, Int>? = null
            field.onBoundary = {
                originalBoundary?.invoke()
                if (!changed) {
                    changed = true
                    published = field.selectionStart to field.selectionEnd
                    when (request) {
                        "one" -> field.setSelection(4)
                        "two" -> field.setSelection(6, 10)
                        "raw" -> TextSelection.setSelection(requireNotNull(field.text), 7, 8)
                    }
                }
            }
            withSelectionSwap(field) {
                field.setSelection(10, 6)
                assertEquals(10 to 6, published)
                val expected = when (request) {
                    "one" -> 4 to 4
                    "two" -> 6 to 10
                    else -> 7 to 8
                }
                assertEquals(expected, field.selectionStart to field.selectionEnd)
            }
            assertEquals("alpha beta\n", fixture.retained)
            assertTrue(fixture.invalidations.isEmpty())
        }
    }

    @Test fun availabilityCallbacksWaitForSelectionRepairAndKeepNewerIntent() = onMain {
        val fixture = Fixture()
        fixture.admit("availability-selection", "alpha beta\n")
        val field = fixture.field
        var published: Pair<Int, Int>? = null
        field.onAvailabilityChanged = {
            if (published == null) {
                published = field.selectionStart to field.selectionEnd
                field.setSelection(4)
            }
        }
        withSelectionSwap(field, onSwap = { field.isEnabled = false }) {
            field.setSelection(10, 6)
            assertEquals(10 to 6, published)
            assertEquals(4 to 4, field.selectionStart to field.selectionEnd)
        }
        assertEquals("alpha beta\n", fixture.retained)
        assertNull(fixture.lastMutation)
    }

    @Test fun textBufferOwnerAndConnectionChangesCancelAnOlderSelectionRepair() = onMain {
        for (change in listOf("same-length", "text-restored", "buffer", "owner", "connection")) {
            val fixture = Fixture()
            fixture.admit("selection-context-$change", "alpha beta\n")
            val field = fixture.field
            val editable = requireNotNull(field.text)
            val owner = fixture.owner
            val connection = requireNotNull(field.onCreateInputConnection(EditorInfo()))
            withSelectionSwap(field, onSwap = {
                when (change) {
                    "same-length" -> editable.replace(0, 5, "omega")
                    "text-restored" -> {
                        editable.replace(0, 5, "omega")
                        editable.replace(0, 5, "alpha")
                    }
                    "buffer" -> assertTrue(field.withHistoryBinding { field.setText("alpha beta\n") })
                    "owner" -> fixture.admit("replacement-owner", "alpha beta\n")
                    "connection" -> assertNotNull(field.onCreateInputConnection(EditorInfo()))
                }
                TextSelection.setSelection(requireNotNull(field.text), 6, 10)
            }) {
                field.setSelection(10, 6)
                assertEquals(6 to 10, field.selectionStart to field.selectionEnd)
                assertEquals(if (change == "same-length") "omega beta\n" else "alpha beta\n",
                    field.text.toString())
            }
            if (change == "same-length" || change == "text-restored") assertSame(editable, field.text)
            if (change == "buffer") assertNotSame(editable, field.text)
            if (change == "owner") assertNotEquals(owner, fixture.owner)
            if (change == "owner" || change == "connection" || change == "buffer") {
                assertFalse(connection.commitText("retired", 1))
            }
        }
    }

    @Test fun selectionRepairDistinguishesLiveAdmissionReplayAndStaleOwnership() = onMain {
        for (state in listOf("initial", "live", "binding", "unbound-binding", "replay", "stale", "retired")) {
            val fixture = Fixture()
            fixture.admit("selection-eligibility-$state", "alpha beta\n")
            val field = if (state == "initial" || state == "unbound-binding") {
                MarkdownHistoryTextField(fixture.field.context, caretPalette(), NativeTextFieldStyle()).apply {
                    setText("alpha beta\n")
                    setSelection(length())
                }
            } else fixture.field
            if (state == "stale") {
                field.setText("alpha beta\n")
                field.setSelection(field.length())
            }
            if (state == "retired") assertTrue(field.bindSession(null, fixture.owner.admission))
            val checkSelection = {
                withSelectionSwap(field) {
                    field.setSelection(10, 6)
                    val expected = if (state == "initial" || state == "stale" || state == "retired") 6 to 10 else 10 to 6
                    assertEquals(state, expected, field.selectionStart to field.selectionEnd)
                }
            }
            when (state) {
                "binding", "unbound-binding" -> assertTrue(field.withHistoryBinding {
                    field.setText("alpha beta\n")
                    field.setSelection(field.length())
                    checkSelection()
                })
                "replay" -> assertTrue(field.withHistoryReplay { checkSelection() })
                else -> checkSelection()
            }
        }
    }

    @Test fun newerImeSelectionSupersedesAnInFlightProgrammaticRequest() = onMain {
        val fixture = Fixture()
        fixture.admit("ime-selection", "alpha beta\n")
        val field = fixture.field
        val connection = requireNotNull(field.onCreateInputConnection(EditorInfo()))
        withSelectionSwap(field, onSwap = { assertTrue(connection.setSelection(6, 10)) }) {
            field.setSelection(10, 6)
            assertEquals(6 to 10, field.selectionStart to field.selectionEnd)
        }
        assertEquals("alpha beta\n", fixture.retained)
        assertNull(fixture.lastMutation)
        assertTrue(fixture.field.historySettled)
    }

    @Test fun selectionRepairLeavesAnUnrelatedNativePostStateAlone() = onMain {
        val fixture = Fixture()
        fixture.admit("unrelated-selection", "alpha beta\n")
        val field = fixture.field
        withSelectionSwap(field, onSwap = {
            TextSelection.setSelection(requireNotNull(field.text), 7, 8)
        }) {
            field.setSelection(10, 6)
            assertEquals(7 to 8, field.selectionStart to field.selectionEnd)
        }
        assertNull(fixture.lastMutation)
        assertTrue(fixture.invalidations.isEmpty())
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

    @SdkSuppress(minSdkVersion = 29)
    @Test fun nativeMarkdownCaretRetainsArtworkAndLiveInputAcrossPaletteBinds() {
        awaitCaretGrainShader()
        val flat = caretPalette()
        val grain = flat.copy(surfacePreset = NativeGrainPreset(0f, 1f))
        val paper = grain.copy(surfacePreset = NativeGrainPreset(1f, 1f))
        val accent = flat.copy(accent = 0xff245ac4.toInt())
        launchReaderTestActivity().use { scenario ->
            lateinit var fixture: Fixture
            lateinit var editor: CountingField
            lateinit var original: InputConnection
            lateinit var native: CaretPixels
            lateinit var assertRetained: () -> Unit
            var originalConnections = 0
            var accentProbe = 0
            scenario.onActivity { activity ->
                fixture = Fixture(windowContext = activity, palette = flat, style = caretStyle())
                fixture.admit("caret-palette", CARET_SOURCE)
                editor = fixture.field
                val originalContext = fixture.originalHistoryContext()
                assertSame("API 29+ keeps its original history context base", originalContext.baseContext,
                    (editor.context as ContextThemeWrapper).baseContext)
                val originalResource = historyCursorResource(originalContext)
                assertNotEquals(0, originalResource)
                assertNotEquals(UiR.drawable.native_editable_cursor, originalResource)
                assertEquals(originalResource, historyCursorResource(editor.context))
                val expectedClass = requireNotNull(
                    AllDocAppearance.foregroundIcon(editor, ColorDrawable(Color.GRAY), flat),
                ).javaClass
                val cursor = requireNotNull(editor.textCursorDrawable)
                assertEquals(expectedClass, cursor.javaClass)
                val wrapper = cursor as DrawableWrapper
                val child = requireNotNull(wrapper.drawable)
                assertSame(wrapper, child.callback)

                val app = AppAppearance(AppTheme.LIGHT, paper = false, tint = false)
                assertEquals(
                    NativeControlStyle(NativeReaderTheme.palette(activity, app)).palette,
                    NativeControlStyle(NativeReaderTheme.palette(activity, app.copy(paper = true))).palette,
                )
                mountCaret(activity, editor)
            }
            assertTrue("The focused, admitted Markdown editor must receive its startup input connection",
                awaitCaretFocus(scenario, editor) { editor.latestReturnedConnection != null })

            scenario.onActivity {
                assertTrue(caretWindowReady(editor))
                val owner = fixture.owner
                val editable = editor.text
                val layout = editor.layout
                val cursor = editor.textCursorDrawable as DrawableWrapper
                val child = requireNotNull(cursor.drawable)
                original = requireNotNull(editor.latestReturnedConnection)
                originalConnections = editor.returnedConnections
                assertTrue(editor.historySettled)

                native = controlledCaretPixels(editor)
                val ink = native.caretIndices()
                assertTrue("The focused native editor must draw a caret on the empty second line", ink.isNotEmpty())
                val line = layout.getLineForOffset(CARET_SOURCE.length)
                assertEquals(1, line)
                val lineTop = layout.getLineTop(line) + editor.extendedPaddingTop - editor.scrollY
                val lineBottom = layout.getLineBottom(line) + editor.extendedPaddingTop - editor.scrollY
                assertTrue("The caret mask must overlap the positioned second line",
                    ink.any { it / editor.width in lineTop until lineBottom })
                accentProbe = ink.maxByOrNull { Color.alpha(native.visible[it]) }!!
                assertTrue("The caret must expose a core pixel for the accent endpoint",
                    Color.alpha(native.visible[accentProbe]) >= 128)
                assertTrue("The flat cursor uses the original gray accent", matchesAccent(native.visible[accentProbe], flat.accent))
                val bounds = cursor.copyBounds()
                assertFalse("Native Editor must position the cached caret", bounds.isEmpty)
                val padding = Rect()
                val hasPadding = cursor.getPadding(padding)
                val intrinsic = cursor.intrinsicWidth to cursor.intrinsicHeight
                val state = cursor.state.copyOf()
                val level = cursor.level
                val visible = cursor.isVisible
                val direction = cursor.layoutDirection
                assertRetained = {
                    assertSame(cursor, editor.textCursorDrawable)
                    assertSame(child, cursor.drawable)
                    assertSame(cursor, child.callback)
                    assertEquals(bounds, cursor.bounds)
                    assertEquals(bounds, child.bounds)
                    val currentPadding = Rect()
                    assertEquals(hasPadding, cursor.getPadding(currentPadding))
                    assertEquals(padding, currentPadding)
                    assertEquals(intrinsic, cursor.intrinsicWidth to cursor.intrinsicHeight)
                    assertArrayEquals(state, cursor.state)
                    assertEquals(level, cursor.level)
                    assertEquals(visible, cursor.isVisible)
                    assertEquals(direction, cursor.layoutDirection)
                    assertSame(editable, editor.text)
                    assertSame(layout, editor.layout)
                    assertEquals(CARET_SOURCE.length, editor.selectionStart)
                    assertEquals(CARET_SOURCE.length, editor.selectionEnd)
                    assertEquals(CARET_SOURCE, fixture.retained)
                    assertEquals(owner, fixture.owner)
                    assertEquals(0L, fixture.version)
                    assertTrue(caretWindowReady(editor))
                }

                editor.isCursorVisible = false
                editor.bindMarkdownAppearance(grain)
                assertFalse("A grain bind must preserve the hidden cursor", editor.isCursorVisible)
                val textured = controlledCaretPixels(editor)
                assertRetained()
                assertArrayEquals("Text and backdrop stay flat while the caret is hidden", native.hidden, textured.hidden)
                assertCaretCoverage(native, textured)
                assertTrue("Foreground grain must change RGB in the actual native caret",
                    ink.any { (native.visible[it] and 0xffffff) != (textured.visible[it] and 0xffffff) })

                editor.bindMarkdownAppearance(paper)
                assertFalse(editor.isCursorVisible)
                val withPaper = controlledCaretPixels(editor)
                assertRetained()
                assertArrayEquals("Background grain alone must leave the foreground caret unchanged",
                    textured.visible, withPaper.visible)
                assertArrayEquals(textured.hidden, withPaper.hidden)

                editor.bindMarkdownAppearance(flat)
                assertFalse(editor.isCursorVisible)
                val recovered = controlledCaretPixels(editor)
                assertRetained()
                assertArrayEquals("Turning foreground grain off must recover the native caret", native.visible, recovered.visible)
                assertArrayEquals(native.hidden, recovered.hidden)

                editor.bindMarkdownAppearance(accent)
                assertFalse("An accent bind must preserve the hidden cursor", editor.isCursorVisible)
            }

            val rebound = awaitCaretAccent(scenario, editor, accentProbe, accent.accent)
            scenario.onActivity {
                assertCaretCoverage(native, rebound)
                assertArrayEquals(native.hidden, rebound.hidden)
                assertRetained()
                assertSame("The platform must keep the captured connection", original, editor.latestReturnedConnection)
                assertEquals("Palette binds must retain the original input connection",
                    originalConnections, editor.returnedConnections)
                assertTrue("The original connection must still commit after all palette binds", original.commitText("kept", 1))
                val finalText = CARET_SOURCE + "kept"
                assertEquals(finalText, editor.text.toString())
                assertEquals(finalText, fixture.retained)
                assertEquals(finalText.length, editor.selectionStart)
                assertEquals(finalText.length, editor.selectionEnd)
                assertEquals(1L, fixture.version)
                assertTrue(editor.historySettled)
                val edit = requireNotNull(fixture.lastMutation)
                assertEquals(CARET_SOURCE.length, edit.beforeLength)
                assertEquals(CARET_SOURCE.length, edit.start)
                assertEquals("", edit.removed)
                assertEquals("kept", edit.inserted)
                assertEquals(MarkdownHistoryTextField.Selection(CARET_SOURCE.length, CARET_SOURCE.length), edit.beforeSelection)
                assertEquals(MarkdownHistoryTextField.Selection(finalText.length, finalText.length), edit.afterSelection)
                assertEquals(1, fixture.history.groupCount)
                assertTrue(original.performContextMenuAction(android.R.id.undo))
                assertEquals(CARET_SOURCE, editor.text.toString())
                assertEquals(CARET_SOURCE, fixture.retained)
                assertEquals(CARET_SOURCE.length, editor.selectionStart)
                assertEquals(CARET_SOURCE.length, editor.selectionEnd)
                assertTrue(original.performContextMenuAction(android.R.id.redo))
                assertEquals(finalText, editor.text.toString())
                assertEquals(finalText, fixture.retained)
                assertEquals(finalText.length, editor.selectionStart)
                assertEquals(finalText.length, editor.selectionEnd)
                assertTrue(fixture.invalidations.isEmpty())
                assertTrue(fixture.rejections.isEmpty())
            }
        }
    }

    @SdkSuppress(minSdkVersion = 29)
    @Test fun publicNativeTextFieldConstructorsKeepStockCaretPaletteBehavior() {
        awaitCaretGrainShader()
        val flat = caretPalette()
        val grain = flat.copy(surfacePreset = NativeGrainPreset(0f, 1f))
        val accent = grain.copy(accent = 0xff245ac4.toInt())
        launchReaderTestActivity().use { scenario ->
            lateinit var peers: List<NativeTextField>
            lateinit var wrapperClass: Class<out android.graphics.drawable.Drawable>
            scenario.onActivity { activity ->
                val context = ContextThemeWrapper(activity, R.style.AllDocMarkdownHistoryTheme)
                val default = NativeTextField(context, flat)
                val explicit = NativeTextField(context, flat, caretStyle())
                wrapperClass = requireNotNull(
                    AllDocAppearance.foregroundIcon(default, ColorDrawable(Color.GRAY), flat),
                ).javaClass
                default.applyStyle(caretStyle())
                peers = listOf(default, explicit)
            }
            for (stock in peers) {
                scenario.onActivity { activity -> mountCaret(activity, stock) }
                assertTrue("The public stock field must have window focus", awaitCaretFocus(scenario, stock))
                lateinit var cursor: android.graphics.drawable.Drawable
                lateinit var native: CaretPixels
                var probe = 0
                scenario.onActivity {
                    cursor = requireNotNull(stock.textCursorDrawable)
                    assertNotEquals("Ordinary fields keep stock caret artwork", wrapperClass, cursor.javaClass)
                    native = controlledCaretPixels(stock)
                    val ink = native.caretIndices()
                    assertTrue("The stock peer must have positive native caret coverage", ink.isNotEmpty())
                    probe = ink.maxByOrNull { Color.alpha(native.visible[it]) }!!
                    assertTrue("The stock cursor uses the original accent", matchesAccent(native.visible[probe], flat.accent))
                    stock.isCursorVisible = false

                    stock.applyPalette(grain)
                    assertFalse(stock.isCursorVisible)
                    val withGrain = controlledCaretPixels(stock)
                    assertArrayEquals("The stock caret stays flat when foreground grain turns on", native.visible, withGrain.visible)
                    assertArrayEquals(native.hidden, withGrain.hidden)
                    assertSame(cursor, stock.textCursorDrawable)

                    stock.applyPalette(accent)
                    assertFalse(stock.isCursorVisible)
                }
                val rebound = awaitCaretAccent(scenario, stock, probe, accent.accent)
                scenario.onActivity {
                    assertCaretCoverage(native, rebound)
                    assertArrayEquals(native.hidden, rebound.hidden)
                    assertSame(cursor, stock.textCursorDrawable)
                }
            }
        }
    }

    @SdkSuppress(minSdkVersion = 29)
    @Test fun nativeMarkdownCaretBlinkFollowsStockInCommittedWindowFrames() {
        awaitCaretGrainShader()
        val palette = caretPalette().copy(surfacePreset = NativeGrainPreset(0f, 1f))
        launchReaderTestActivity().use { scenario ->
            lateinit var editor: MarkdownHistoryTextField
            lateinit var stock: NativeTextField
            scenario.onActivity { activity ->
                editor = MarkdownHistoryTextField(activity, palette, caretStyle())
                stock = NativeTextField(editor.context, palette, caretStyle())
                mountCaret(activity, stock)
            }
            val stockObservation = observeCommittedCaretBlink(scenario, stock)
            scenario.onActivity { activity -> mountCaret(activity, editor) }
            val markdownObservation = observeCommittedCaretBlink(scenario, editor, requireNativeCaret = true)
            assumeTrue("Unqualified blink comparison: no visible stock caret in committed samples",
                stockObservation.sawVisible)
            assertTrue("The Markdown caret must appear in committed samples when the matched stock caret does",
                markdownObservation.sawVisible)
            val environment = "API ${Build.VERSION.SDK_INT}, " +
                "animators enabled=${ValueAnimator.areAnimatorsEnabled()}, Markdown phases=${markdownObservation.blinked}"
            assumeTrue("Autonomous blink comparison unverified. The stock control did not demonstrate phases ($environment)",
                stockObservation.blinked)
            assertTrue("The Markdown caret must blink when the matched stock caret blinks", markdownObservation.blinked)
        }
    }

    @SdkSuppress(minSdkVersion = 28, maxSdkVersion = 28)
    @Test fun nativeApi28MarkdownCaretReusesStockArtworkAndRetainsLiveInput() {
        awaitCaretGrainShader()
        val flat = caretPalette()
        val grain = flat.copy(surfacePreset = NativeGrainPreset(0f, 1f))
        val paper = grain.copy(surfacePreset = NativeGrainPreset(1f, 1f))
        for (night in listOf(false, true)) {
            val expectedLayoutDirection = if (night) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            val expectedTextDirection = if (night) View.TEXT_DIRECTION_RTL else View.TEXT_DIRECTION_LTR
            launchReaderTestActivity().use { scenario ->
                lateinit var fixture: Fixture
                lateinit var editor: CountingField
                lateinit var stock: NativeTextField
                lateinit var stockPixels: CaretPixels
                var stockWidth = 0
                var stockHeight = 0
                scenario.onActivity { activity ->
                    val mode = if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                    val outer = ContextThemeWrapper(activity, R.style.Theme_AllDoc).apply {
                        applyOverrideConfiguration(Configuration().apply { uiMode = mode })
                    }
                    fixture = Fixture(windowContext = outer, palette = flat, style = caretStyle())
                    fixture.admit("api28-caret-$night", CARET_SOURCE)
                    editor = fixture.field
                    val originalContext = fixture.originalHistoryContext()
                    assertEquals(mode, editor.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
                    assertEquals(mode, originalContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
                    val originalResource = historyCursorResource(originalContext)
                    assertNotEquals(0, originalResource)
                    assertNotEquals(UiR.drawable.native_editable_cursor, originalResource)
                    assertEquals("The production field must select the common resource marker",
                        UiR.drawable.native_editable_cursor, historyCursorResource(editor.context))
                    val wrapper = requireNotNull(editor.context.getDrawable(UiR.drawable.native_editable_cursor))
                    assertSame("Public context loads must return the per-field instance", wrapper,
                        editor.context.getDrawable(UiR.drawable.native_editable_cursor))
                    assertTrue("The marker must resolve to native artwork", wrapper is DrawableWrapper)
                    val child = requireNotNull((wrapper as DrawableWrapper).drawable)
                    assertSame(wrapper, child.callback)
                    assertNull(wrapper.constantState)
                    assertTrue(editor.nativeHistoryDisabled)
                    stock = NativeTextField(originalContext, flat, caretStyle())
                    for (field in listOf(stock, editor)) {
                        field.layoutDirection = expectedLayoutDirection
                        field.textDirection = expectedTextDirection
                    }
                    mountCaret(activity, stock)
                }
                assertTrue("The independent stock control must be attached and focused", awaitCaretFocus(scenario, stock))
                scenario.onActivity { activity ->
                    assertEquals("Mounted stock layout direction", expectedLayoutDirection, stock.layoutDirection)
                    assertEquals("Mounted stock text direction", expectedTextDirection, stock.textDirection)
                    stockPixels = controlledCaretPixels(stock)
                    assertTrue("The original stock cursor must draw positive ink", stockPixels.caretIndices().isNotEmpty())
                    stockWidth = stock.width
                    stockHeight = stock.height
                    mountCaret(activity, editor)
                }
                assertTrue("The admitted Markdown field must receive its original platform input connection",
                    awaitCaretFocus(scenario, editor) { editor.latestReturnedConnection != null })
                scenario.onActivity {
                    assertTrue(caretWindowReady(editor))
                    assertEquals("Mounted Markdown layout direction", expectedLayoutDirection, editor.layoutDirection)
                    assertEquals("Mounted Markdown text direction", expectedTextDirection, editor.textDirection)
                    assertTrue("The initial cursor must be requested visible", editor.isCursorVisible)
                    val original = requireNotNull(editor.latestReturnedConnection)
                    val returned = editor.returnedConnections
                    val editable = editor.text
                    val layout = editor.layout
                    val owner = fixture.owner
                    assertTrue(editor.historySettled)
                    assertEquals(stockWidth, editor.width)
                    assertEquals(stockHeight, editor.height)
                    val native = controlledCaretPixels(editor)
                    val ink = native.caretIndices()
                    assertTrue("The actual native Markdown caret must draw positive ink", ink.isNotEmpty())
                    val line = layout.getLineForOffset(CARET_SOURCE.length)
                    assertEquals(1, line)
                    val top = layout.getLineTop(line) + editor.extendedPaddingTop - editor.scrollY
                    val bottom = layout.getLineBottom(line) + editor.extendedPaddingTop - editor.scrollY
                    assertTrue("The native caret must overlap the positioned empty second line",
                        ink.any { it / editor.width in top until bottom })
                    assertCaretCoverage(stockPixels, native)
                    assertArrayEquals("The flat native caret must match the independent stock peer",
                        stockPixels.visible, native.visible)
                    assertArrayEquals(stockPixels.hidden, native.hidden)
                    val wrapper = editor.context.getDrawable(UiR.drawable.native_editable_cursor) as DrawableWrapper
                    val child = requireNotNull(wrapper.drawable)
                    val bounds = wrapper.copyBounds()
                    assertFalse("Editor must position the real resource-bound drawable", bounds.isEmpty)
                    val padding = Rect()
                    val hasPadding = wrapper.getPadding(padding)
                    val dimensions = wrapper.intrinsicWidth to wrapper.intrinsicHeight
                    val state = wrapper.state.copyOf()
                    val level = wrapper.level
                    val visible = wrapper.isVisible
                    val direction = wrapper.layoutDirection
                    editor.isCursorVisible = false

                    fun rebound(palette: ControlPalette): CaretPixels {
                        editor.bindMarkdownAppearance(palette)
                        assertFalse("Binding must preserve requested hidden state", editor.isCursorVisible)
                        val pixels = controlledCaretPixels(editor)
                        assertFalse("Manual visibility probing must restore hidden state", editor.isCursorVisible)
                        assertArrayEquals("Only the caret may change", native.hidden, pixels.hidden)
                        assertCaretCoverage(native, pixels)
                        assertSame(wrapper, editor.context.getDrawable(UiR.drawable.native_editable_cursor))
                        assertSame(child, wrapper.drawable)
                        assertSame(wrapper, child.callback)
                        assertEquals(bounds, wrapper.bounds)
                        assertEquals(bounds, child.bounds)
                        val actualPadding = Rect()
                        assertEquals(hasPadding, wrapper.getPadding(actualPadding))
                        assertEquals(padding, actualPadding)
                        assertEquals(dimensions, wrapper.intrinsicWidth to wrapper.intrinsicHeight)
                        assertArrayEquals(state, wrapper.state)
                        assertEquals(level, wrapper.level)
                        assertEquals(visible, wrapper.isVisible)
                        assertEquals(direction, wrapper.layoutDirection)
                        assertSame(editable, editor.text)
                        assertSame(layout, editor.layout)
                        assertEquals(CARET_SOURCE.length, editor.selectionStart)
                        assertEquals(CARET_SOURCE.length, editor.selectionEnd)
                        assertTrue(caretWindowReady(editor))
                        return pixels
                    }

                    val textured = rebound(grain)
                    assertTrue("Foreground grain must change RGB inside the real native caret",
                        ink.any { (native.visible[it] and 0xffffff) != (textured.visible[it] and 0xffffff) })
                    assertArrayEquals("Paper-only changes preserve foreground caret pixels",
                        textured.visible, rebound(paper).visible)
                    assertArrayEquals("Flat return restores the exact stock caret",
                        native.visible, rebound(flat).visible)
                    assertArrayEquals("Pie keeps native construction-theme ink on app accent changes",
                        native.visible, rebound(flat.copy(accent = 0xff245ac4.toInt())).visible)
                    assertSame(original, editor.latestReturnedConnection)
                    assertEquals(returned, editor.returnedConnections)
                    assertEquals(owner, fixture.owner)
                    assertEquals(0L, fixture.version)
                    assertTrue("The original platform connection must commit after all binds", original.commitText("kept", 1))
                    val finalText = CARET_SOURCE + "kept"
                    assertEquals(finalText, editor.text.toString())
                    assertEquals(finalText, fixture.retained)
                    assertEquals(finalText.length, editor.selectionStart)
                    assertEquals(finalText.length, editor.selectionEnd)
                    assertEquals(1L, fixture.version)
                    assertTrue(editor.historySettled)
                    val edit = requireNotNull(fixture.lastMutation)
                    assertEquals(CARET_SOURCE.length, edit.beforeLength)
                    assertEquals(CARET_SOURCE.length, edit.start)
                    assertEquals("", edit.removed)
                    assertEquals("kept", edit.inserted)
                    assertEquals(MarkdownHistoryTextField.Selection(CARET_SOURCE.length, CARET_SOURCE.length), edit.beforeSelection)
                    assertEquals(MarkdownHistoryTextField.Selection(finalText.length, finalText.length), edit.afterSelection)
                    assertEquals(1, fixture.history.groupCount)
                    assertTrue(original.performContextMenuAction(android.R.id.undo))
                    assertEquals(CARET_SOURCE, editor.text.toString())
                    assertEquals(CARET_SOURCE, fixture.retained)
                    assertEquals(CARET_SOURCE.length, editor.selectionStart)
                    assertEquals(CARET_SOURCE.length, editor.selectionEnd)
                    assertTrue(original.performContextMenuAction(android.R.id.redo))
                    assertEquals(finalText, editor.text.toString())
                    assertEquals(finalText, fixture.retained)
                    assertEquals(finalText.length, editor.selectionStart)
                    assertEquals(finalText.length, editor.selectionEnd)
                    assertTrue(fixture.invalidations.isEmpty())
                    assertTrue(fixture.rejections.isEmpty())
                }
            }
        }
    }

    @SdkSuppress(minSdkVersion = 28, maxSdkVersion = 28)
    @Test fun markdownCaretKeepsApi28ConstructionThemeInkAcrossPaletteBinds() {
        val flat = caretPalette()
        launchReaderTestActivity().use { scenario ->
            lateinit var fallback: NativeTextField
            lateinit var stock: NativeTextField
            lateinit var stockPixels: CaretPixels
            scenario.onActivity { activity ->
                val base = R.style.AllDocMarkdownHistoryTheme
                val original = ContextThemeWrapper(activity, base)
                val selected = AllDocApi28MarkdownCaret.historyContext(activity, base, base)
                assertTrue("Rejected overlay returns the original history context", selected is ContextThemeWrapper)
                assertSame(activity, (selected as ContextThemeWrapper).baseContext)
                val originalResource = historyCursorResource(original)
                assertNotEquals(0, originalResource)
                assertNotEquals(UiR.drawable.native_editable_cursor, originalResource)
                assertEquals(originalResource, historyCursorResource(selected))
                val undo = selected.obtainStyledAttributes(
                    null, intArrayOf(android.R.attr.allowUndo), android.R.attr.editTextStyle, 0,
                )
                try { assertFalse(undo.getBoolean(0, true)) } finally { undo.recycle() }
                // This exercises helper preflight rejection and native fallback ink.
                fallback = NativeTextField(selected, flat, caretStyle())
                assertNull(AllDocApi28MarkdownCaret.attach(fallback, flat))
                stock = NativeTextField(original, flat, caretStyle())
                mountCaret(activity, stock)
            }
            assertTrue("The independent fallback stock peer must have window focus", awaitCaretFocus(scenario, stock))
            scenario.onActivity { activity ->
                stockPixels = controlledCaretPixels(stock)
                assertTrue("The stock control must draw a real caret", stockPixels.caretIndices().isNotEmpty())
                mountCaret(activity, fallback)
            }
            assertTrue("The preflight fallback control must have window focus", awaitCaretFocus(scenario, fallback))
            scenario.onActivity {
                val native = controlledCaretPixels(fallback)
                assertTrue("The original fallback context must yield positive native ink", native.caretIndices().isNotEmpty())
                assertCaretCoverage(stockPixels, native)
                assertArrayEquals(stockPixels.visible, native.visible)
                assertArrayEquals(stockPixels.hidden, native.hidden)
                fallback.isCursorVisible = false
                for (palette in listOf(flat.copy(surfacePreset = NativeGrainPreset(0f, 1f)),
                    flat.copy(accent = 0xff245ac4.toInt()), flat)) {
                    fallback.applyPalette(palette)
                    assertFalse(fallback.isCursorVisible)
                    val rebound = controlledCaretPixels(fallback)
                    assertArrayEquals(native.visible, rebound.visible)
                    assertArrayEquals(native.hidden, rebound.hidden)
                }
            }
        }
    }

    private fun historyCursorResource(context: Context): Int {
        val attrs = context.obtainStyledAttributes(
            null, intArrayOf(android.R.attr.textCursorDrawable), android.R.attr.editTextStyle, 0,
        )
        return try {
            attrs.getResourceId(0, 0)
        } finally {
            attrs.recycle()
        }
    }

    private fun caretPalette() = ControlPalette(Color.WHITE, Color.WHITE, Color.BLACK, Color.DKGRAY,
        Color.GRAY, Color.WHITE, Color.LTGRAY, Color.GRAY)

    private fun caretStyle() = NativeTextFieldStyle(radiusDp = 0f, outlined = false)

    private fun mountCaret(activity: ReaderTestActivity, editor: NativeTextField) {
        val multiline = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        if (editor.inputType != multiline) {
            editor.setSingleLine(false)
            editor.inputType = multiline
        }
        editor.gravity = Gravity.TOP or Gravity.START
        editor.setHorizontallyScrolling(false)
        editor.showSoftInputOnFocus = false
        editor.isHorizontalScrollBarEnabled = false
        editor.isVerticalScrollBarEnabled = false
        if (editor.text?.toString() != CARET_SOURCE) editor.setText(CARET_SOURCE)
        editor.setSelection(CARET_SOURCE.length)
        activity.setContentView(FrameLayout(activity).apply {
            setBackgroundColor(Color.WHITE)
            addView(editor, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        })
        editor.requestFocus()
    }

    private fun caretWindowReady(editor: NativeTextField): Boolean =
        editor.isAttachedToWindow && editor.isShown && editor.isLaidOut && !editor.isLayoutRequested &&
            editor.width > 0 && editor.height > 0 && editor.layout != null && editor.isFocused && editor.hasWindowFocus()

    private fun awaitCaretFocus(
        scenario: ActivityScenario<ReaderTestActivity>,
        editor: NativeTextField,
        readyForInput: () -> Boolean = { true },
    ): Boolean {
        val deadline = SystemClock.uptimeMillis() + 5_000
        do {
            var ready = false
            scenario.onActivity { ready = caretWindowReady(editor) && readyForInput() }
            if (ready) return true
            SystemClock.sleep(16)
        } while (SystemClock.uptimeMillis() < deadline)
        return false
    }

    private fun awaitCaretGrainShader() {
        NoiseTexture.prepare()
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND) == null && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(16)
        }
        assertNotNull("Shared foreground shader must be ready", NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND))
    }

    private data class CaretPixels(val hidden: IntArray, val visible: IntArray) {
        fun caretIndices(): List<Int> = visible.indices.filter {
            Color.alpha(hidden[it]) == 0 && Color.alpha(visible[it]) > 0
        }
    }

    private fun controlledCaretPixels(editor: NativeTextField): CaretPixels {
        val wasVisible = editor.isCursorVisible
        return try {
            editor.isCursorVisible = false
            val hidden = drawEditorPixels(editor)
            editor.isCursorVisible = true
            CaretPixels(hidden, drawEditorPixels(editor))
        } finally {
            editor.isCursorVisible = wasVisible
        }
    }

    private fun drawEditorPixels(editor: NativeTextField): IntArray {
        val bitmap = Bitmap.createBitmap(editor.width, editor.height, Bitmap.Config.ARGB_8888)
        return try {
            editor.draw(Canvas(bitmap))
            IntArray(bitmap.width * bitmap.height).also {
                bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun assertCaretCoverage(flat: CaretPixels, rebound: CaretPixels) {
        assertEquals("Caret silhouette", flat.caretIndices(), rebound.caretIndices())
        assertTrue("Caret alpha must remain within one raster rounding step",
            flat.visible.indices.all { abs(Color.alpha(flat.visible[it]) - Color.alpha(rebound.visible[it])) <= 1 })
    }

    private fun awaitCaretAccent(
        scenario: ActivityScenario<ReaderTestActivity>,
        editor: NativeTextField,
        probe: Int,
        accent: Int,
    ): CaretPixels {
        val deadline = SystemClock.uptimeMillis() + 5_000
        do {
            var match: CaretPixels? = null
            scenario.onActivity {
                assertTrue(caretWindowReady(editor))
                assertFalse(editor.isCursorVisible)
                val pixels = controlledCaretPixels(editor)
                if (matchesAccent(pixels.visible[probe], accent)) match = pixels
            }
            match?.let { return it }
            SystemClock.sleep(16)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("The retained native caret did not reach the rebound accent")
    }

    private fun matchesAccent(pixel: Int, accent: Int): Boolean =
        Color.alpha(pixel) >= 128 && abs(Color.red(pixel) - Color.red(accent)) <= 2 &&
            abs(Color.green(pixel) - Color.green(accent)) <= 2 && abs(Color.blue(pixel) - Color.blue(accent)) <= 2

    private data class CaretBlinkObservation(val sawVisible: Boolean, val blinked: Boolean)

    private fun observeCommittedCaretBlink(
        scenario: ActivityScenario<ReaderTestActivity>,
        editor: NativeTextField,
        requireNativeCaret: Boolean = false,
    ): CaretBlinkObservation {
        assumeTrue("Unqualified blink observation: the field never acquired stable window focus", awaitCaretFocus(scenario, editor))
        var crop: Rect? = null
        lateinit var observer: ViewTreeObserver
        var focusChanged = false
        val windowFocus = ViewTreeObserver.OnWindowFocusChangeListener { if (!it) focusChanged = true }
        val fieldFocus = ViewTreeObserver.OnGlobalFocusChangeListener { _, next -> if (next !== editor) focusChanged = true }

        fun qualifiedWindow(): Boolean {
            if (focusChanged || !caretWindowReady(editor)) return false
            assertTrue("The focused field must keep its cursor requested visible", editor.isCursorVisible)
            return true
        }

        var readyForProbe = false
        scenario.onActivity {
            readyForProbe = qualifiedWindow()
            if (!readyForProbe) return@onActivity
            val baseline = controlledCaretPixels(editor)
            val offset = baseline.caretIndices().maxByOrNull { Color.alpha(baseline.visible[it]) }
                ?: return@onActivity
            val location = IntArray(2).also(editor::getLocationInWindow)
            val x = offset % editor.width
            val y = offset / editor.width
            crop = Rect(maxOf(0, x - 1) + location[0], y + location[1],
                minOf(editor.width, x + 2) + location[0], y + 1 + location[1])
            observer = editor.viewTreeObserver
            observer.addOnWindowFocusChangeListener(windowFocus)
            observer.addOnGlobalFocusChangeListener(fieldFocus)
        }
        assumeTrue("Unqualified blink observation: window focus or layout changed before the caret probe", readyForProbe)
        if (requireNativeCaret) {
            assertNotNull("The focused Markdown field constructed with grain must draw a positioned native caret", crop)
        } else {
            assumeTrue("Unqualified blink observation: no positioned stock caret probe", crop != null)
        }
        val region = requireNotNull(crop)
        try {
            // Qualify one initial frame before sampling. All subsequent captures are passive.
            try {
                copyOwnedCommittedReaderWindow(scenario, editor, "initial caret frame", { it }) {
                    Rect(region)
                }.recycle()
            } catch (_: TimeoutException) {
                assumeTrue("Unqualified blink observation: no stable initial committed frame", false)
            }
            val deadline = SystemClock.uptimeMillis() + 4_000
            var sawVisible = false
            var sawHiddenAfterVisible = false
            var blinked = false
            do {
                val result = CompletableFuture<Boolean?>()
                var focused = false
                scenario.onActivity { activity ->
                    focused = qualifiedWindow()
                    if (!focused) return@onActivity
                    val bitmap = Bitmap.createBitmap(region.width(), region.height(), Bitmap.Config.ARGB_8888)
                    try {
                        PixelCopy.request(activity.window, region, bitmap, { status ->
                            try {
                                val present = if (status == PixelCopy.SUCCESS) {
                                    (0 until bitmap.width).any { x -> bitmap.getPixel(x, 0) != Color.WHITE }
                                } else null
                                result.complete(present)
                            } finally {
                                bitmap.recycle()
                            }
                        }, Handler(Looper.getMainLooper()))
                    } catch (failure: RuntimeException) {
                        bitmap.recycle()
                        throw failure
                    }
                }
                assumeTrue("Unqualified blink observation: window or field focus changed", focused)
                val present = try { result.get(1, TimeUnit.SECONDS) } catch (_: TimeoutException) { null }
                scenario.onActivity { focused = qualifiedWindow() }
                assumeTrue("Unqualified blink observation: window or field focus changed during capture", focused)
                assumeTrue("Unqualified blink observation: PixelCopy produced no committed caret sample", present != null)
                if (present == true) {
                    blinked = sawHiddenAfterVisible
                    sawVisible = true
                } else if (sawVisible) {
                    sawHiddenAfterVisible = true
                }
                if (!blinked) SystemClock.sleep(32)
            } while (!blinked && SystemClock.uptimeMillis() < deadline)
            var stable = false
            scenario.onActivity { stable = qualifiedWindow() }
            assumeTrue("Unqualified blink observation: window or field focus changed", stable)
            return CaretBlinkObservation(sawVisible, blinked)
        } finally {
            scenario.onActivity {
                if (observer.isAlive) {
                    observer.removeOnWindowFocusChangeListener(windowFocus)
                    observer.removeOnGlobalFocusChangeListener(fieldFocus)
                }
            }
        }
    }

    private companion object {
        const val CARET_SOURCE = "Markdown\n"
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

    private fun withSelectionSwap(
        field: MarkdownHistoryTextField,
        onSwap: () -> Unit = {},
        block: () -> Unit,
    ) {
        val editable = requireNotNull(field.text)
        var swapped = false
        val observer = object : SpanWatcher, NoCopySpan {
            override fun onSpanAdded(text: Spannable, what: Any, start: Int, end: Int) = Unit
            override fun onSpanRemoved(text: Spannable, what: Any, start: Int, end: Int) = Unit
            override fun onSpanChanged(text: Spannable, what: Any, oldStart: Int, oldEnd: Int,
                newStart: Int, newEnd: Int) {
                if (!swapped && what === TextSelection.SELECTION_END &&
                    TextSelection.getSelectionStart(text) == 10 && TextSelection.getSelectionEnd(text) == 6) {
                    swapped = true
                    TextSelection.setSelection(text, 6, 10)
                    onSwap()
                }
            }
        }
        editable.setSpan(observer, 0, editable.length, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
        try {
            block()
            assertTrue("The public span fixture must perform its one synchronous swap", swapped)
        } finally {
            editable.removeSpan(observer)
        }
    }

    private fun onMain(block: () -> Unit) = instrumentation.runOnMainSync { block() }

    private class Fixture(
        night: Boolean = false,
        windowContext: Context? = null,
        private val palette: ControlPalette = ControlPalette(Color.BLACK, Color.DKGRAY, Color.WHITE, Color.LTGRAY,
            Color.CYAN, Color.BLACK, Color.BLUE, Color.GRAY),
        style: NativeTextFieldStyle = NativeTextFieldStyle(),
    ) {
        private val app = InstrumentationRegistry.getInstrumentation().targetContext
        private val configuration = Configuration(app.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        }
        private val context = ContextThemeWrapper(windowContext ?: app.createConfigurationContext(configuration), R.style.Theme_AllDoc)
        val field = CountingField(context, palette, style).apply {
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

        fun originalHistoryContext() = ContextThemeWrapper(context, R.style.AllDocMarkdownHistoryTheme)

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

    private class CountingField(context: Context, palette: ControlPalette, style: NativeTextFieldStyle) :
        MarkdownHistoryTextField(context, palette, style) {
        private var initialized = false
        var endCalls = 0
        var batchEndSignals = 0
        var returnedConnections = 0
        var latestReturnedConnection: InputConnection? = null
            private set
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

        override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? =
            super.onCreateInputConnection(outAttrs).also {
                if (initialized && it != null) {
                    latestReturnedConnection = it
                    returnedConnections++
                }
            }

        fun dispatchDetachForFixture() {
            super.onDetachedFromWindow()
            detachReturned = true
        }
    }
}
