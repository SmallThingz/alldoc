package app.smallthingz.alldoc.editing

import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MarkdownEditResultEntryTest {
    private val expectedUid = 10123
    private val expectedPackage = "app.example.caller"

    @Test fun unavailableInitialIdentityKeepsTheValidatedResultRecipient() {
        MarkdownEditResultEntry.requireInitialCallerMatches(
            Process.INVALID_UID, null, expectedUid, expectedPackage)
    }

    @Test fun exposedInitialIdentityMustMatchBothRecipientFields() {
        MarkdownEditResultEntry.requireInitialCallerMatches(
            expectedUid, expectedPackage, expectedUid, expectedPackage)
    }

    @Test fun partiallyAvailableInitialIdentityIsRejected() {
        assertRejected(Process.INVALID_UID, expectedPackage)
        assertRejected(expectedUid, null)
    }

    @Test fun differentOrMalformedInitialIdentityIsRejected() {
        assertRejected(expectedUid + 1, expectedPackage)
        assertRejected(expectedUid, "app.example.other")
        assertRejected(expectedUid + 1, "app.example.other")
        assertRejected(Process.INVALID_UID, "")
        assertRejected(Process.INVALID_UID - 1, null)
    }

    private fun assertRejected(uid: Int, packageName: String?) {
        assertThrows(IllegalArgumentException::class.java) {
            MarkdownEditResultEntry.requireInitialCallerMatches(uid, packageName, expectedUid, expectedPackage)
        }
    }
}
