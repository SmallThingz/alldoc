package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class MountedReaderRetryFrameStabilityTest {
    private fun MatchingWindowCommits<Rect>.drawAndCommit(frame: Rect): Boolean {
        beforeDraw(frame)
        return acceptCommit()
    }

    @Test fun persistentMovementNeverAdmitsAFrame() {
        val gate = MatchingWindowCommits<Rect>()
        repeat(20) {
            assertFalse(gate.drawAndCommit(Rect(468, 772, 2026, 860)))
            assertFalse(gate.drawAndCommit(Rect(468, 773, 2026, 859)))
        }
    }

    @Test fun onePixelBreaksThePairAndMissingGeometryClearsItsHistory() {
        val gate = MatchingWindowCommits<Rect>()
        val initial = Rect(468, 773, 2026, 859)
        val moved = Rect(468, 772, 2026, 859)
        assertFalse(gate.drawAndCommit(initial))
        assertFalse(gate.drawAndCommit(moved))
        gate.beforeDraw(null)
        assertFalse(gate.drawAndCommit(Rect(moved)))
        assertTrue(gate.drawAndCommit(Rect(moved)))
    }

    @Test fun skippedTraversalInvalidatesBothTheMatchingPairAndItsQueuedCommit() {
        val gate = MatchingWindowCommits<Rect>()
        val a = Rect(468, 773, 2026, 859)
        assertFalse(gate.drawAndCommit(a))
        gate.beforeDraw(Rect(a))
        // An intervening traversal B occurs after A's callback was submitted, before delivery.
        gate.beforeDraw(null)
        assertFalse(gate.acceptCommit())
        assertFalse(gate.drawAndCommit(Rect(a)))
        assertTrue(gate.drawAndCommit(Rect(a)))
    }

    @Test fun cancelledPreDrawWithDifferentGeometryAlsoBreaksThePair() {
        val gate = MatchingWindowCommits<Rect>()
        val a = Rect(468, 773, 2026, 859)
        assertFalse(gate.drawAndCommit(a))
        gate.beforeDraw(Rect(468, 772, 2026, 859))
        // Replacement pre-draw, with no commit for the intervening geometry.
        assertFalse(gate.drawAndCommit(Rect(a)))
        assertTrue(gate.drawAndCommit(Rect(a)))
    }

    @Test fun matchingCommittedFramesReachOneCopyAndPostCopyMovementStillFails() {
        checkOwnedPdfWindowFixtureAdmission()
        launchReaderTestActivity().use { scenario ->
            lateinit var root: View
            scenario.onActivity {
                it.verifyTestDisplay()
                root = it.window.decorView
            }
            var deliveredCommits = 0
            var copies = 0
            var image: Bitmap? = null
            val initial = Rect(1, 1, 9, 9)
            val moved = Rect(1, 2, 9, 9)
            val failure = runCatching {
                copyOwnedCommittedWindow(scenario, root, "moving-retry-frame", { frame: Rect ->
                    assertTrue("The first changed commit needs a matching successor", deliveredCommits >= 3)
                    assertEquals(moved, frame)
                    frame
                }, SystemClock.uptimeMillis() + 3_000, { it.verifyTestDisplay() }, { it.window },
                    requireMatchingCommits = true, onFrameCommittedForTest = { deliveredCommits++ },
                    afterCopyForTest = { copies++; image = it }) {
                    if (deliveredCommits == 0 || image != null) initial else moved
                }.recycle()
            }.exceptionOrNull()
            assertEquals(1, copies)
            assertTrue(checkNotNull(image).isRecycled)
            assertTrue(generateSequence(failure) { it.cause }.any {
                it is AssertionError && it.message == "expected:<$moved> but was:<$initial>"
            })
        }
    }
}
