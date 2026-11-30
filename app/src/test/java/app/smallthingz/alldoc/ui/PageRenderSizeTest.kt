package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.engine.DIAGRAM_PAGE_RASTER_WIDTH_LIMIT
import app.smallthingz.alldoc.engine.officeRasterCanServe
import app.smallthingz.alldoc.engine.officeRasterSide
import app.smallthingz.alldoc.engine.wordFitRasterSide
import app.smallthingz.alldoc.state.ViewportState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PageRenderSizeTest {
    private val budget = 48L * 1024 * 1024

    private fun needsPageRaster(bytes: Int, budget: Long, renderedWidth: Int, targetWidth: Int,
        requestedFit: WordPageFit?, renderedFit: WordPageFit?) =
        needsPageRaster(bytes, budget, renderedWidth, requestedFit?.let {
            renderedFit?.matches(it.viewportWidth, it.sideways, it.budget) == true
        }) { targetWidth }

    @Test fun wordFitChoosesTheSameDecodedWidthAndNativeTierAfterZoomOrModelEviction() {
        val aspect = 1400f / 1082f
        val fit = WordPageFit(1080, false, budget)
        val fitWidth = pageRenderWidth(fit.viewportWidth, 1f, aspect, false, budget)
        val zoomWidth = pageRenderWidth(fit.viewportWidth, 1.5f, aspect, false, budget)
        assertEquals(1080, fitWidth)
        assertEquals(1620, zoomWidth)
        val fitBytes = fitWidth * 1397 * 4
        val zoomBytes = zoomWidth * 2096 * 4

        // Cold fit takes the native base. Zoom still requests a higher decoded and native tier.
        val coldSide = wordFitRasterSide(fitWidth, 1082)
        assertEquals(1400, coldSide)
        assertTrue(needsPageRaster(fitBytes, budget, fitWidth, zoomWidth, null, fit))
        val zoomSide = officeRasterSide(zoomWidth, 1082, 1400, aspect)
        assertEquals(2800, zoomSide)

        // The generic policies permit two different warm results. Fit must override both decisions.
        assertFalse(needsPageRaster(zoomBytes, budget, zoomWidth, fitWidth, null, null))
        assertTrue(needsPageRaster(zoomBytes, budget, zoomWidth, fitWidth, fit, null))
        val genericSide = officeRasterSide(fitWidth, 2164, 2800, aspect)
        assertTrue(officeRasterCanServe(zoomSide, genericSide, wordFit = false))
        assertFalse(officeRasterCanServe(zoomSide, coldSide, wordFit = true))
        assertTrue(officeRasterCanServe(coldSide, coldSide, wordFit = true))
        assertFalse(needsPageRaster(fitBytes, budget, fitWidth, fitWidth, fit, fit))

        // A small generic request reuses the warm detail tier. Actual base coverage decides the fit boundary.
        assertTrue(officeRasterCanServe(zoomSide, officeRasterSide(320, 2164, 2800, aspect), wordFit = false))
        assertEquals(1400, wordFitRasterSide(1082, 1082))
        assertEquals(2800, wordFitRasterSide(1083, 1082))
    }

    @Test fun wordFitAccountsForItsRequestEvenWhenThePublishedBitmapWasReduced() {
        val fit = WordPageFit(1080, false, budget)
        assertFalse(needsPageRaster(4_000_000, budget, 900, 1080, fit, fit))
        assertTrue(needsPageRaster(4_000_000, budget, 900, 1080, fit, fit.copy(viewportWidth = 900)))
        assertTrue(needsPageRaster(4_000_000, budget, 900, 1080, fit, fit.copy(sideways = true)))
        assertTrue(needsPageRaster(4_000_000, budget, 900, 1080, fit, fit.copy(budget = budget / 2)))
        assertTrue(needsPageRaster(budget.toInt() + 1, budget, 1080, 1080, fit, fit))
    }

    @Test fun nativeDiagramReturnsToTheColdFitWidthAfterAnUnderBudgetZoomBase() {
        val aspect = 124f / 800f
        val cold = pageRenderWidth(1080, 1f, aspect, false, budget)
        val zoom = pageRenderWidth(1080, 1.5f, aspect, false, budget)
        val limit = DIAGRAM_PAGE_RASTER_WIDTH_LIMIT
        val zoomBitmap = minOf(zoom, limit)
        assertEquals(1080, cold)
        assertEquals(1620, zoom)
        assertEquals(1600, zoomBitmap)
        val coldBytes = cold * 168 * 4
        val zoomBytes = zoomBitmap * 248 * 4
        val zoomMatch = cappedPageFitMatches(limit, 1.5f, false, cold) { zoom }
        assertNull(zoomMatch)
        assertTrue(needsPageRaster(coldBytes, budget, cold, zoomMatch) { zoom })
        assertFalse(needsPageRaster(zoomBytes, budget, zoom, null) { cold })

        val warmMatch = cappedPageFitMatches(limit, 1f, false, zoomBitmap) { cold }
        assertTrue(needsPageRaster(zoomBytes, budget, zoom, warmMatch) { cold })
        val coldMatch = cappedPageFitMatches(limit, 1f, false, cold) { cold }
        assertFalse(needsPageRaster(coldBytes, budget, cold, coldMatch) { cold })
        assertTrue(needsPageRaster(budget.toInt() + 1, budget, cold, coldMatch) { cold })

        val rotatedFit = pageRenderWidth(1080, 1f, aspect, true, budget)
        assertTrue(rotatedFit > limit)
        val sameCap = cappedPageFitMatches(limit, 1f, false, zoomBitmap) { rotatedFit }
        assertFalse(needsPageRaster(zoomBytes, budget, zoom, sameCap) { rotatedFit })
        assertNull(cappedPageFitMatches(null, 1f, false, zoomBitmap) { error("custom renderer") })
        assertNull(cappedPageFitMatches(limit, 1f, true, zoomBitmap) { error("selected labels") })
        assertNull(cappedPageFitMatches(limit, 1f, false, zoomBitmap) { null })
    }

    @Test fun layoutAspectDoesNotChangeWithRasterResolution() {
        val documentAspect = 1.4142135f
        val expected = documentAspect * .8f / .9f
        val rasterAspects = mutableSetOf<Float>()
        for (rasterWidth in listOf(317, 719, 1439, 2879)) {
            val rasterHeight = (rasterWidth * documentAspect).toInt()
            // Different integer raster ratios must not drive the row's zoomed geometry.
            rasterAspects += rasterHeight.toFloat() / rasterWidth * .8f / .9f
            val aspect = pageDisplayAspect(documentAspect, .9f, .8f)
            assertEquals(expected, aspect, 0f)
            assertEquals(600f * expected * 8f,
                nativePageImageExtent(600f, 900f, aspect, ViewportState(zoom = 8f), false, 0f), .001f)
        }
        assertTrue(rasterAspects.size > 1)
        assertEquals(documentAspect, pageDisplayAspect(documentAspect, 1f, 1f), 0f)
    }

    @Test fun croppedContentGetsViewportPixelsOnTheDisplayedAxis() {
        assertEquals(1080, pageRenderWidth(1080, 1f, 2f, false, budget))
        assertEquals(1800, pageRenderWidth(1080, 1f, 2f, false, budget, .6f, .75f))
        assertEquals(720, pageRenderWidth(1080, 1f, 2f, true, budget, .6f, .75f))
        assertEquals(1440, pageRenderWidth(1080, 2f, 2f, true, budget, .6f, .75f))
        assertEquals("Full-page behavior is unchanged", 1620,
            pageRenderWidth(1080, 1.5f, 2f, false, budget, 1f, 1f))
    }

    @Test fun cropCannotExpandTheFullRasterBudgetOrNativeWidthLimit() {
        for (sideways in listOf(false, true)) for (aspect in listOf(.25f, 1f, 2f, 8f)) {
            val bytes = 2L * 1024 * 1024
            val width = pageRenderWidth(1600, 8f, aspect, sideways, bytes, .5f, .5f)
            assertTrue(width in 1..4096)
            assertTrue("Budget must use the uncropped aspect", width.toDouble() * width * aspect * 4 <= bytes)
        }
        assertEquals(4096, pageRenderWidth(1600, 8f, .25f, false, budget, .5f, .5f))
    }

    @Test fun firstMarginProbeFitsDetectionWithoutLimitingLaterDetail() {
        val detail = pageRenderWidth(720, 2f, 2f, false, budget, .6f, .6f)
        val probe = pageMarginProbeWidth(detail, 2f)
        assertEquals(2048, probe)
        assertTrue(probe * 2 <= 4096)
        assertEquals(2400, detail)
        assertEquals(720, pageMarginProbeWidth(720, 2f))
        assertEquals(4096, pageMarginProbeWidth(4096, .5f))
    }

}
