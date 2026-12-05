package app.smallthingz.alldoc.ui

import android.content.ClipData
import android.os.PersistableBundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class NativeRangeClipboardRestorationTest {
    @Test fun nonemptyRestoreReadsTheWrittenClipBeforeSignaling() {
        val original = ClipData.newPlainText("Saved label", "Saved text").apply {
            addItem(ClipData.Item("Second item"))
            description.extras = PersistableBundle().apply { putString("saved-metadata", "original") }
        }
        val readback = ClipData.newPlainText("Saved label", "Saved text").apply {
            addItem(ClipData.Item("Second item"))
        }
        val fixture = Fixture(original)
        fixture.write = {
            assertSame(original, it)
            fixture.clip = readback
        }

        fixture.restore()

        assertNotSame(original, fixture.clip)
        assertSame(readback, fixture.clip)
        assertEquals(listOf("read", "write", "read", "restored"), fixture.events)
    }

    @Test fun emptyAndReadableEmptyTextUseDifferentProofs() {
        val empty = Fixture(null)
        empty.restore()
        assertNull(empty.clip)
        assertEquals(listOf("read", "write", "read", "presence", "restored"), empty.events)

        val blank = ClipData.newPlainText("Saved label", "")
        val readableBlank = Fixture(blank)
        readableBlank.restore()
        assertSame(blank, readableBlank.clip)
        assertEquals(listOf("read", "write", "read", "restored"), readableBlank.events)

        val missingBlank = Fixture(blank)
        missingBlank.write = { missingBlank.clip = null }
        assertThrows(IllegalStateException::class.java) { missingBlank.restore() }
        assertEquals(listOf("read", "write", "read"), missingBlank.events)
    }

    @Test fun preWriteWithoutCurrentOwnershipMakesNoRestorationAttempt() {
        val original = ClipData.newPlainText("Saved label", "Saved text")
        val foreign = ClipData.newPlainText("Document text", "Authored selection")
        val replaced = Fixture(original).apply { clip = foreign }
        val unreadable = Fixture(original).apply { this.unreadable = true }
        val absent = Fixture(original).apply { clip = null }
        val retimedCopy = Fixture(original).apply { clipboardTimestamp++ }
        for (fixture in listOf(replaced, unreadable, absent, retimedCopy)) {
            val failure = assertThrows(IllegalStateException::class.java) { fixture.restore() }
            assertEquals("Clipboard ownership changed; current contents preserved", failure.message)
            assertEquals(listOf("read"), fixture.events)
        }
        assertSame(foreign, replaced.clip)
    }

    @Test fun foreignReplacementAfterTheWriteCannotSignalOrTriggerAnotherWrite() {
        val original = ClipData.newPlainText("Saved label", "Saved text")
        val replacements = listOf(
            ClipData.newPlainText("Foreign label", "Saved text"),
            ClipData.newPlainText("Saved label", "Foreign text"),
            ClipData.newPlainText("Saved label", "Saved text").apply { addItem(ClipData.Item("Foreign item")) },
        )
        for (foreign in replacements) {
            val fixture = Fixture(original)
            fixture.write = { fixture.clip = foreign }

            assertThrows(IllegalStateException::class.java) { fixture.restore() }

            assertSame(foreign, fixture.clip)
            assertEquals(listOf("read", "write", "read"), fixture.events)
        }
    }

    @Test fun sameContentReadbackWithTheSameMarkerAndNewTimestampIsStale() {
        val original = ClipData.newPlainText("Document text", "Authored selection")
        val fixture = Fixture(original)
        val stale = fixture.markedCopy()
        fixture.write = {
            fixture.clip = stale
            fixture.clipboardTimestamp++
        }

        assertThrows(IllegalStateException::class.java) { fixture.restore() }

        assertSame(stale, fixture.clip)
        assertEquals(listOf("read", "write", "read"), fixture.events)
    }

    @Test fun failedOrAmbiguousReadbackCannotReportStaleSuccess() {
        val noOp = Fixture(ClipData.newPlainText("Document text", "Authored selection"))
        val oldCopy = noOp.clip
        noOp.write = {}
        assertThrows(IllegalStateException::class.java) { noOp.restore() }
        assertSame(oldCopy, noOp.clip)
        assertEquals(listOf("read", "write", "read"), noOp.events)

        val unreadable = Fixture(null)
        unreadable.write = {
            unreadable.clip = null
            unreadable.unreadable = true
        }
        assertThrows(IllegalStateException::class.java) { unreadable.restore() }
        assertEquals(listOf("read", "write", "read", "presence"), unreadable.events)

        val replacedEmpty = Fixture(null)
        val blank = ClipData.newPlainText("Foreign label", "")
        replacedEmpty.write = { replacedEmpty.clip = blank }
        assertThrows(IllegalStateException::class.java) { replacedEmpty.restore() }
        assertSame(blank, replacedEmpty.clip)
        assertEquals(listOf("read", "write", "read"), replacedEmpty.events)
    }

    @Test fun weakCallerCannotAuthorizeRestorationAfterFocusOrWindowLoss() {
        val original = ClipData.newPlainText("Saved label", "Saved text")
        val unfocused = Fixture(original).apply { focusedToken = null }
        assertThrows(IllegalStateException::class.java) { unfocused.restore() }
        assertEquals(emptyList<String>(), unfocused.events)

        val replacedWindow = Fixture(original)
        replacedWindow.afterRead = { replacedWindow.focusedToken = Any() }
        assertThrows(IllegalStateException::class.java) { replacedWindow.restore() }
        assertEquals(listOf("read"), replacedWindow.events)

        val lostOnWrite = Fixture(original)
        lostOnWrite.write = {
            lostOnWrite.clip = it
            lostOnWrite.focusedToken = null
        }
        assertThrows(IllegalStateException::class.java) { lostOnWrite.restore() }
        assertEquals(listOf("read", "write"), lostOnWrite.events)

        val replacedAfterRead = Fixture(original)
        replacedAfterRead.afterRead = {
            if (replacedAfterRead.events.size == 3) replacedAfterRead.focusedToken = Any()
        }
        assertThrows(IllegalStateException::class.java) { replacedAfterRead.restore() }
        assertEquals(listOf("read", "write", "read"), replacedAfterRead.events)

        val lostOnPresence = Fixture(null)
        lostOnPresence.afterPresence = { lostOnPresence.focusedToken = null }
        assertThrows(IllegalStateException::class.java) { lostOnPresence.restore() }
        assertEquals(listOf("read", "write", "read", "presence"), lostOnPresence.events)
    }

    @Test fun rollbackAcceptsAnAttemptedWriteWithAReadMarkerAndNoEarlierTimestamp() {
        val original = ClipData.newPlainText("Saved label", "Saved text")
        val fixture = Fixture(original, observeCopy = false)
        val primary = IllegalStateException("Injected after a marked write reached the clipboard")

        fixture.restore(primary)

        assertSame(original, fixture.clip)
        assertEquals(listOf("read", "write", "read", "restored"), fixture.events)
        assertEquals(0, primary.suppressed.size)
    }

    @Test fun throwingRestoreWriteIsAttemptedOnceAndPreservesTheOriginalFailure() {
        val original = ClipData.newPlainText("Saved label", "Saved text")
        val cleanup = IllegalStateException("Injected restore write failure")
        val standalone = Fixture(original)
        standalone.write = {
            standalone.clip = it
            throw cleanup
        }
        assertSame(cleanup, assertThrows(IllegalStateException::class.java) { standalone.restore() })
        assertEquals(listOf("read", "write"), standalone.events)

        val primary = AssertionError("Injected Copy failure")
        val rollback = Fixture(original)
        rollback.write = { throw cleanup }
        rollback.restore(primary)
        assertSame(cleanup, primary.suppressed.single())
        assertEquals(listOf("read", "write"), rollback.events)
    }

    private class Fixture(private val original: ClipData?, observeCopy: Boolean = true) {
        private val marker = "this invocation"
        var clipboardTimestamp = 1L
        private val observedTime = clipboardTimestamp.takeIf { observeCopy }
        var clip: ClipData? = markedCopy()
        var unreadable = false
        var focusedToken: Any? = Any()
        val events = mutableListOf<String>()
        var afterRead: () -> Unit = {}
        var afterPresence: () -> Unit = {}
        var write: (ClipData?) -> Unit = { clip = it }

        private val clipboard = NativeTestRangeClipboard(
            focusedWindowToken = { focusedToken },
            readClip = {
                events += "read"
                val result = if (unreadable) null else clip
                afterRead()
                result
            },
            hasClip = {
                events += "presence"
                val present = unreadable || clip != null
                afterPresence()
                present
            },
            writeClip = {
                events += "write"
                write(it)
            },
        )

        fun markedCopy(): ClipData = ClipData.newPlainText("Document text", "Authored selection").apply {
            description.extras = PersistableBundle().apply { putString(NATIVE_READER_COPY_TEST_MARKER, marker) }
        }

        private fun hasInvocationMark(clip: ClipData): Boolean =
            clip.description.extras?.getString(NATIVE_READER_COPY_TEST_MARKER) == marker

        fun restore(primaryFailure: Throwable? = null) {
            clipboard.restore(original, ownsWrite = { current ->
                hasInvocationMark(current) && (observedTime == null || clipboardTimestamp == observedTime)
            }, hasInvocationMark = ::hasInvocationMark, assertOwner = {},
                onRestored = { events += "restored" }, primaryFailure = primaryFailure)
        }
    }
}
