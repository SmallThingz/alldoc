package app.smallthingz.alldoc.ui

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MountedReaderRetryOrientationTest {
    private val portrait = Configuration.ORIENTATION_PORTRAIT
    private val landscape = Configuration.ORIENTATION_LANDSCAPE

    @Test fun dynamicRequestsCanSettleOnEitherAxisAfterRestore() {
        val requests = listOf(
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
            ActivityInfo.SCREEN_ORIENTATION_BEHIND,
            ActivityInfo.SCREEN_ORIENTATION_USER,
            ActivityInfo.SCREEN_ORIENTATION_FULL_USER,
            ActivityInfo.SCREEN_ORIENTATION_SENSOR,
            ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR,
            ActivityInfo.SCREEN_ORIENTATION_NOSENSOR,
        )
        for (request in requests) {
            assertTrue("request=$request should allow landscape after portrait",
                matchesRetryOrientation(request, portrait, landscape, 2400, 1080, layoutPending = false))
            assertTrue("request=$request should allow portrait after landscape",
                matchesRetryOrientation(request, landscape, portrait, 1080, 2400, layoutPending = false))
        }
    }

    @Test fun dynamicRequestsRequireAValidConfigurationWithMatchingWindowBounds() {
        val request = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        assertFalse(matchesRetryOrientation(request, portrait, Configuration.ORIENTATION_UNDEFINED, 2400, 1080,
            layoutPending = false))
        assertFalse(matchesRetryOrientation(request, portrait, landscape, 1080, 2400, layoutPending = false))
        assertFalse(matchesRetryOrientation(request, landscape, portrait, 2400, 1080, layoutPending = false))
        assertFalse(matchesRetryOrientation(request, portrait, landscape, 1080, 1080, layoutPending = false))
        assertFalse(matchesRetryOrientation(request, portrait, landscape, 2400, 0, layoutPending = false))
        assertFalse(matchesRetryOrientation(request, landscape, portrait, 0, 2400, layoutPending = false))
    }

    @Test fun dynamicRestoreWaitsForPendingDecorLayout() {
        val request = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        assertFalse(matchesRetryOrientation(request, portrait, landscape, 2400, 1080, layoutPending = true))
        assertTrue(matchesRetryOrientation(request, portrait, landscape, 2400, 1080, layoutPending = false))
    }

    @Test fun fixedRequestsRequireTheirSavedConfiguration() {
        val portraitRequests = listOf(
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
            ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT,
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT,
            ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT,
        )
        for (request in portraitRequests) {
            assertTrue("request=$request",
                matchesRetryOrientation(request, portrait, portrait, 1080, 2400, layoutPending = false))
            assertFalse("request=$request",
                matchesRetryOrientation(request, portrait, landscape, 2400, 1080, layoutPending = false))
        }
        val landscapeRequests = listOf(
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
            ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE,
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
            ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE,
        )
        for (request in landscapeRequests) {
            assertTrue("request=$request",
                matchesRetryOrientation(request, landscape, landscape, 2400, 1080, layoutPending = false))
            assertFalse("request=$request",
                matchesRetryOrientation(request, landscape, portrait, 1080, 2400, layoutPending = false))
            assertFalse("request=$request",
                matchesRetryOrientation(request, landscape, landscape, 1080, 2400, layoutPending = false))
        }
    }

    @Test fun lockedRequestRequiresTheSavedAxisAfterRestore() {
        val request = ActivityInfo.SCREEN_ORIENTATION_LOCKED
        assertTrue(matchesRetryOrientation(request, portrait, portrait, 1080, 2400, layoutPending = false))
        assertTrue(matchesRetryOrientation(request, landscape, landscape, 2400, 1080, layoutPending = false))
        assertFalse(matchesRetryOrientation(request, portrait, landscape, 2400, 1080, layoutPending = false))
        assertFalse(matchesRetryOrientation(request, landscape, portrait, 1080, 2400, layoutPending = false))
    }
}
