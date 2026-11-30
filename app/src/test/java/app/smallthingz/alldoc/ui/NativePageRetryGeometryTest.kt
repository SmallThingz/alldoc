package app.smallthingz.alldoc.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NativePageRetryGeometryTest {
    @Test fun scrolledFailedPageKeepsRetryBelowHeaderAndPlaceholderBelowRetry() {
        val pageTop = -100
        val retryTop = nativePageRetryPosition(pageTop, 900, 80, 520, 48, 8f, false)
        assertEquals(188f, retryTop, 0f)
        assertEquals(88f, pageTop + retryTop, 0f)
        val textTop = nativePagePlaceholderTop(180, 620, retryTop, retryTop + 48, 8)
        assertEquals(244, textTop)
        assertTrue(textTop >= retryTop + 48 + 8)
    }

    @Test fun horizontalPageIntersectionClearsSideChromeAndPageEdges() {
        // Page spans viewport x=-120..480; the unobscured viewport is x=24..336.
        val x = nativePageRetryPosition(-120, 600, 24, 336, 96, 8f, true)
        assertEquals(352f, x, 0f)
        assertEquals(328f, -120 + x + 96, 0f)
        // An entering page ends before the viewport edge: the page itself is the limit.
        assertEquals(96f, nativePageRetryPosition(200, 200, 24, 520, 96, 8f, true), 0f)
    }

    @Test fun crampedIntersectionDropsMarginBeforeClippingEnlargedControl() {
        assertEquals(50f, nativePageRetryPosition(0, 300, 50, 130, 80, 8f, false), 0f)
        assertEquals(50f, nativePageRetryPosition(0, 300, 50, 130, 80, 8f, true), 0f)
        assertEquals(52f, nativePageRetryPosition(0, 300, 50, 134, 80, 8f, false), 0f)
        assertEquals(52f, nativePageRetryPosition(0, 300, 50, 134, 80, 8f, true), 0f)
    }

    @Test fun insetOnlyChangeMovesRetryWithoutChangingPageOrControlSize() {
        val before = nativePageRetryPosition(-100, 900, 0, 600, 48, 8f, false)
        val after = nativePageRetryPosition(-100, 900, 120, 520, 48, 8f, false)
        assertEquals(120f, after - before, 0f)
    }

    @Test fun undersizedOrEmptyIntersectionKeepsPositionBoundedByPage() {
        // Neither axis can contain an 80px control, but each placement covers the visible 30px.
        assertEquals(50f, nativePageRetryPosition(0, 200, 50, 80, 80, 8f, false), 0f)
        assertEquals(0f, nativePageRetryPosition(0, 200, 50, 80, 80, 8f, true), 0f)
        assertEquals(0f, nativePageRetryPosition(0, 40, 0, 40, 80, 8f, false), 0f)
        for (alignEnd in listOf(false, true)) {
            for (pageStart in listOf(-500, -100, 0, 250, 600)) {
                val position = nativePageRetryPosition(pageStart, 200, 120, 80, 48, 8f, alignEnd)
                assertTrue(position.isFinite() && position in 0f..152f)
            }
        }
    }
}
