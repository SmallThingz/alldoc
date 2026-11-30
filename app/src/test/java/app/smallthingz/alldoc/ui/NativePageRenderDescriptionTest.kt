package app.smallthingz.alldoc.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class NativePageRenderDescriptionTest {
    @Test fun pageWithoutAnExcerptKeepsItsRenderStatus() {
        assertEquals("Page 2, Ready", nativePageRenderDescription(1, hasImage = true, failed = false))
        assertEquals("Page 3, Loading", nativePageRenderDescription(2, hasImage = false, failed = false))
    }

    @Test fun pageWithoutAnExcerptKeepsItsRecoveryInformation() {
        assertEquals("Page 1, Unavailable, tap to retry", nativePageRenderDescription(0, hasImage = false, failed = true))
        assertEquals("Page 4, Detail unavailable", nativePageRenderDescription(3, hasImage = true, failed = true))
    }
}
