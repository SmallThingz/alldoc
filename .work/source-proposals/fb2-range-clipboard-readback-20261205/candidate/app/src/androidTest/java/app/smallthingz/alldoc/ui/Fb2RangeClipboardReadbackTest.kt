package app.smallthingz.alldoc.ui

import android.content.ClipData
import android.content.ClipDescription
import android.os.PersistableBundle
import org.junit.Assert.*
import org.junit.Test

class Fb2RangeClipboardReadbackTest {
    private val label = "test sentinel"
    private val expected = "AllDoc coastal story\nNorth cove\nThe tide"

    private fun marked(label: String, text: String, marker: String) = ClipData.newPlainText(label, text).apply {
        description.extras = PersistableBundle().apply { putString(NATIVE_READER_COPY_TEST_MARKER, marker) }
    }

    private inner class Fixture {
        val previous = marked("Document text", expected, "earlier invocation")
        var clip: ClipData? = previous
        var focused: Any? = Any()
        var writes = 0
        var confirmed = false
        var write: (ClipData?) -> Unit = { clip = it }
        val custody = Fb2RangeClipboard(NativeTestRangeClipboard({ focused }, { clip }, { clip != null }, {
            writes++
            write(it)
        }), label, expected)

        fun interruptedPublication(copy: Boolean) {
            val fault = IllegalStateException("Interrupted after publication")
            assertSame(fault, assertThrows(IllegalStateException::class.java) {
                custody.writeSentinel(ClipData.newPlainText(label, label)) {
                    clip = it
                    if (!copy) throw fault
                }
                assertTrue(custody.sentinel.observe(clip))
                custody.copy { mark ->
                    clip = marked("Document text", expected, mark)
                    throw fault
                }
            })
            assertTrue(custody.sentinel.attempted)
            assertEquals(copy, custody.result.attempted)
        }

        fun restore() = custody.restore(previous, {}, { confirmed = true })

        fun assertRefused() {
            val foreign = clip
            assertThrows(IllegalStateException::class.java) { restore() }
            assertSame(foreign, clip)
            assertEquals(0, writes)
            assertFalse(confirmed)
        }
    }

    @Test fun interruptedSentinelAndRealCopyEachRestoreTheEarlyPreimageOnce() {
        for (copy in listOf(false, true)) {
            val f = Fixture()
            f.interruptedPublication(copy)
            f.restore()
            assertSame(f.previous, f.clip)
            assertEquals(1, f.writes)
            assertTrue(f.confirmed)
        }
    }

    @Test fun interruptedWritesRejectForeignMarkAndSameMarkWithChangedPayload() {
        for (copy in listOf(false, true)) {
            for (changePayload in listOf(false, true)) {
                val f = Fixture()
                f.interruptedPublication(copy)
                val own = checkNotNull(f.clip)
                val mark = checkNotNull(own.description.extras?.getString(NATIVE_READER_COPY_TEST_MARKER))
                f.clip = marked(own.description.label.toString(),
                    if (changePayload) "Different text" else own.getItemAt(0).text.toString(),
                    if (changePayload) mark else "foreign invocation")
                f.assertRefused()
            }
        }
    }

    @Test fun observedTimestampMustStillMatchForEitherWriteRole() {
        for (copy in listOf(false, true)) {
            for (changeTimestamp in listOf(false, true)) {
                val f = Fixture()
                f.custody.writeSentinel(ClipData.newPlainText(label, label)) { f.clip = it }
                if (copy) {
                    assertTrue(f.custody.sentinel.observe(f.clip))
                    assertTrue(f.custody.copy { mark ->
                        f.clip = marked("Document text", expected, mark)
                        true
                    })
                }
                val published = checkNotNull(f.clip)
                var time = 41L
                val timedDescription = object : ClipDescription(published.description) {
                    override fun getTimestamp(): Long = time
                }.apply { extras = published.description.extras }
                val current: ClipData = object : ClipData(published) {
                    override fun getDescription(): ClipDescription = timedDescription
                }
                f.clip = current
                val role = if (copy) f.custody.result else f.custody.sentinel
                assertEquals(41L, current.description.timestamp)
                assertTrue(role.observe(current))
                if (changeTimestamp) {
                    time = 42L
                    assertEquals(42L, current.description.timestamp)
                    f.assertRefused()
                } else {
                    f.restore()
                    assertSame(f.previous, f.clip)
                    assertEquals(1, f.writes)
                    assertTrue(f.confirmed)
                }
            }
        }
    }

    @Test fun interruptedResultRequiresPinnedFocusAndReadbackRejectsAnEqualTextNoOp() {
        val lost = Fixture()
        lost.interruptedPublication(true)
        lost.focused = Any()
        lost.assertRefused()

        val stale = Fixture()
        stale.interruptedPublication(true)
        stale.write = {}
        assertThrows(IllegalStateException::class.java) { stale.restore() }
        assertEquals(1, stale.writes)
        assertFalse(stale.confirmed)
    }
}
