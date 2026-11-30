package app.smallthingz.alldoc.editing

import android.net.Uri
import app.smallthingz.alldoc.api.MarkdownEditWire
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Private source fixtures; Android compilation/execution is not implied by their presence. */
class MarkdownEditResultFilesTest {
    private val id = "fb8ae1de-fbf0-49a5-8b5d-7c5cc6fc30db"
    private val base = "content://${MarkdownEditWire.RESULT_AUTHORITY}/edit-results/$id/"

    @Test fun onlyTheCanonicalPublishedLeafIsAddressable() {
        assertEquals(id, MarkdownEditResultFiles.requestId(Uri.parse(base + "edited.md")))
        for (leaf in listOf("input.md", "binding.record", "result.record", "result.record.pending", "drafts/checkpoint.draft", ".lock")) {
            val uri = Uri.parse(base + leaf)
            assertTrue("Reserved paths must not fall through to the legacy provider", MarkdownEditResultFiles.handles(uri))
            rejected(uri)
        }
    }

    @Test fun alternateSpellingsCannotAddressTheSameResult() {
        val valid = base + "edited.md"
        for (value in listOf(
            valid + "?displayName=other.md", valid + "#other", valid + "/", valid.replace("/edited.md", "/%65dited.md"),
            valid.replace("/edit-results/", "/%65dit-results/"), valid.replace(id, id.uppercase()),
            valid.replace("content://", "file://"), valid.replace(MarkdownEditWire.RESULT_AUTHORITY, "other.provider"),
            valid.replace("/edited.md", "/../input.md"), valid.replace(id, "1-1-1-1-1"),
        )) rejected(Uri.parse(value))
    }

    private fun rejected(uri: Uri) {
        try {
            MarkdownEditResultFiles.requestId(uri)
            fail("Unexpected result address: $uri")
        } catch (_: IllegalArgumentException) {
            // Address rejected before opening a request store or payload.
        }
    }
}
