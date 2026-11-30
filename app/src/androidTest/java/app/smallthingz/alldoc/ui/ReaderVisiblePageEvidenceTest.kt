package app.smallthingz.alldoc.ui

import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReaderVisiblePageEvidenceTest {
    private fun row(page: Int, completed: Boolean): JSONObject {
        val bitmap = JSONObject().put("identityTag", page + 200).put("generationId", 1)
            .put("width", 600).put("height", 800).put("config", "ARGB_8888").put("recycled", false)
        val base = JSONObject().put("wrapperTag", page + 100).put("bitmap", bitmap)
        return JSONObject().put("page", page).put("shown", true).put("attached", true)
            .put("publishedBase", if (completed) base else JSONObject.NULL)
            .put("draw", if (!completed) JSONObject.NULL else JSONObject()
                .put("currentPageCompleted", true).put("latestAttemptCompleted", true)
                .put("lastCompletedImageDraw", JSONObject().put("documentEpoch", 7).put("page", page)
                    .put("publicationEpoch", 9).put("base", JSONObject(base.toString()))))
    }

    private fun frame(vararg rows: JSONObject): JSONObject = JSONObject().put("documentEpoch", 7)
        .put("publicationEpoch", 9).put("disposed", false).put("shown", true).put("attached", true)
        .put("pages", JSONArray(rows.toList()))

    @Test fun secondPartiallyVisibleLoadingPagePreventsSettledCapture() {
        val visible = readerExposedPageIndexes(Rect(0, 100, 400, 700), listOf(
            0 to Rect(0, 0, 400, 600), 1 to Rect(0, 620, 400, 1220), 2 to Rect(0, 1240, 400, 1840)))
        assertEquals(listOf(0, 1), visible)
        assertFalse(readerVisibleDrawsCompleted(frame(row(0, true), row(1, false), row(2, false)), 7, visible))
        assertTrue(readerVisibleDrawsCompleted(frame(row(0, true), row(1, true), row(2, false)), 7, visible))
    }

    @Test fun clippedOffscreenAndEdgeTouchChildrenDoNotBecomeVisible() {
        val visible = readerExposedPageIndexes(Rect(100, 100, 400, 700), listOf(
            0 to Rect(0, 0, 400, 100), 1 to Rect(0, 100, 400, 700),
            2 to Rect(0, 700, 400, 1200), 3 to Rect(400, 100, 800, 700)))
        assertEquals(listOf(1), visible)
        assertTrue(readerVisibleDrawsCompleted(frame(row(0, false), row(1, true), row(2, false)), 7, visible))
        assertFalse(readerVisibleDrawsCompleted(frame(row(1, true)), 7, emptyList()))
    }

    @Test fun missingVisibleRowStalePublicationOrLaterIncompleteAttemptRejects() {
        assertFalse(readerVisibleDrawsCompleted(frame(row(0, true)), 7, listOf(0, 1)))
        assertFalse(readerVisibleDrawsCompleted(frame(row(0, true)), 8, listOf(0)))
        val stale = row(0, true)
        stale.getJSONObject("draw").getJSONObject("lastCompletedImageDraw").put("publicationEpoch", 8)
        assertFalse(readerVisibleDrawsCompleted(frame(stale), 7, listOf(0)))
        val partial = row(0, true)
        partial.getJSONObject("draw").put("latestAttemptCompleted", false)
        assertFalse(readerVisibleDrawsCompleted(frame(partial), 7, listOf(0)))
    }

    @Test fun replacedVisibleBitmapRequiresDrawOfCurrentPublishedGeneration() {
        val replaced = row(0, true)
        replaced.getJSONObject("publishedBase").getJSONObject("bitmap").put("generationId", 2)
        assertFalse(readerVisibleDrawsCompleted(frame(replaced), 7, listOf(0)))
        assertFalse(readerVisibleDrawsCompleted(frame(row(0, true)), 7, listOf(-1)))
    }
}
