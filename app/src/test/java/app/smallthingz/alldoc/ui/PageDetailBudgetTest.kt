package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.engine.PageRegion
import org.junit.Assert.*
import org.junit.Test

class PageDetailBudgetTest {
    @Test fun visibleDetailKeepsSourceCoordinatesWithinOneAggregateBudget() {
        for (count in 1..2) for ((width, height) in listOf(4000 to 2000, 2000 to 4000, 1080 to 1920, 514 to 4096, 1 to 4096)) {
            val source = PageRegion(.125f, .25f, .875f, .75f, width, height)
            val result = pageDetailRegion(source, count)
            assertEquals(source.left, result.left, 0f)
            assertEquals(source.top, result.top, 0f)
            assertEquals(source.right, result.right, 0f)
            assertEquals(source.bottom, result.bottom, 0f)
            assertTrue(kotlin.math.abs(result.height - height.toDouble() * result.width / width) <= 1.0)
            assertTrue(result.width in 1..width && result.height in 1..height)
            assertTrue(result.width.toLong() * result.height * 4 * count <= 16L * 1024 * 1024)
            if (width.toLong() * height * 4 <= pageDetailBudget(count)) assertSame(source, result)
        }
    }

    @Test fun nearbyPanReusesHaloButExposedContentAndHigherZoomNeedNewPixels() {
        val visible = PageRegion(.25f, .25f, .5f, .75f, 1000, 2000)
        val halo = pageDetailHalo(visible, 1)
        assertTrue(halo.left < visible.left && halo.right > visible.right)
        assertTrue(halo.top < visible.top && halo.bottom > visible.bottom)
        assertTrue(pageDetailCovers(halo, visible, 1))
        val smallPan = visible.copy(left = .26f, right = .51f)
        assertTrue(pageDetailCovers(halo, smallPan, 1))
        assertEquals(halo, pageDetailHalo(smallPan, 1))
        assertFalse(pageDetailCovers(halo, visible.copy(left = .3f, right = .55f), 1))
        assertFalse(pageDetailCovers(halo, visible.copy(width = 1200, height = 2400), 1))
        assertFalse(pageDetailCovers(halo, visible, 2)) // A second visible page halves this patch's capacity.
    }

    @Test fun haloKeepsVisibleResolutionAndClipsWithinEveryPageEdge() {
        val regions = listOf(
            PageRegion(0f, 0f, .4f, .5f, 1000, 1500),
            PageRegion(.6f, .5f, 1f, 1f, 1000, 1500),
            PageRegion(0f, 0f, 1f, 1f, 1000, 1500),
            PageRegion(.125f, .25f, .875f, .75f, 4000, 2000),
            PageRegion(.125f, .25f, .875f, .75f, 2000, 4000),
            PageRegion(.4f, .1f, .401f, .9f, 1, 4096))
        for (count in 1..2) for (visible in regions) {
            val halo = pageDetailHalo(visible, count)
            val required = pageDetailRegion(visible, count)
            assertTrue(pageDetailCovers(halo, visible, count))
            assertTrue(halo.left in 0f..visible.left && halo.top in 0f..visible.top)
            assertTrue(halo.right in visible.right..1f && halo.bottom in visible.bottom..1f)
            assertTrue(halo.width.toLong() * halo.height * 4 * count <= 16L * 1024 * 1024)
            assertTrue(halo.width.toDouble() / halo.widthFraction >= required.width.toDouble() / required.widthFraction - 1.0)
            assertTrue(halo.height.toDouble() * visible.heightFraction / halo.heightFraction >= required.height - 1.0)
        }
    }

    @Test fun fullBudgetOrFullPageNeedsNoExtraRaster() {
        val fullBudget = PageRegion(.2f, .2f, .7f, .7f, 2048, 2048)
        assertSame(fullBudget, pageDetailHalo(fullBudget, 1))
        val fullPage = PageRegion(0f, 0f, 1f, 1f, 1000, 1500)
        assertSame(fullPage, pageDetailHalo(fullPage, 1))
    }

}
