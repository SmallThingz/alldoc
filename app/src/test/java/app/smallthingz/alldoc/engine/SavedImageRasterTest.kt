package app.smallthingz.alldoc.engine

import app.smallthingz.alldoc.pdf.PageSize
import app.smallthingz.alldoc.ui.needsPageRaster
import app.smallthingz.alldoc.ui.pageRenderWidth
import org.junit.Assert.*
import org.junit.Test

class SavedImageRasterTest {
    private val budget = 48L * 1024 * 1024

    @Test fun intrinsicCeilingStopsNominalZoomUpgradesWithoutChangingTheTarget() {
        val bitmap = Any()
        val proof = requireNotNull(SavedImageRaster.atCeiling(bitmap, 640, 480, 640, 480))
        val bytes = 640 * 480 * 4
        for (scale in listOf(2f, 3f, 4f)) {
            val target = pageRenderWidth(720, scale, .75f, false, budget)
            assertEquals((720 * scale).toInt(), target)
            assertTrue("The previous nominal-width policy would decode again",
                needsPageRaster(bytes, budget, 720, null) { target })
            var checks = 0
            assertFalse(needsPageRaster(bytes, budget, 720, null, sameRaster = {
                checks++
                proof.matches(bitmap, 640, 480, it)
            }) { target })
            assertEquals(1, checks)
        }
    }

    @Test fun realUpgradesRemainRequiredUntilTheDecodedImageReachesItsCeiling() {
        for ((request, width, height) in listOf(Triple(720, 720, 540), Triple(1440, 1440, 1080))) {
            val bitmap = Any()
            val proof = SavedImageRaster.atCeiling(bitmap, 2000, 1500, width, height)
            assertNull(proof)
            assertTrue(needsPageRaster(width * height * 4, budget, request, null,
                sameRaster = { proof?.matches(bitmap, width, height, it) == true }) { request + 720 })
        }
        val bitmap = Any()
        val full = requireNotNull(SavedImageRaster.atCeiling(bitmap, 2000, 1500, 2000, 1500))
        assertFalse(needsPageRaster(2000 * 1500 * 4, budget, 2160, null,
            sameRaster = { full.matches(bitmap, 2000, 1500, it) }) { 2880 })
        assertFalse("A smaller requested raster is not exact equivalence", full.matches(bitmap, 2000, 1500, 1440))
    }

    @Test fun equalDimensionsDoNotAuthorizeAnotherBitmapOrAResampledBase() {
        val bitmap = Any()
        val otherSessionBitmap = Any()
        val proof = requireNotNull(SavedImageRaster.atCeiling(bitmap, 640, 480, 640, 480))
        assertFalse(proof.matches(otherSessionBitmap, 640, 480, 1440))
        assertFalse(proof.matches(bitmap, 639, 480, 1440))
        assertFalse(proof.matches(bitmap, 640, 479, 1440))
        assertFalse(proof.matches(bitmap, 640, 480, 0))
        assertFalse(proof.matches(bitmap, 640, 480, 4097))
        assertTrue(needsPageRaster(640 * 480 * 4, budget, 720, null,
            sameRaster = { proof.matches(otherSessionBitmap, 640, 480, it) }) { 1440 })
    }

    @Test fun budgetAndExplicitFitDecisionsCannotBeOverriddenByCachedPixels() {
        val unexpected: (Int) -> Boolean = { error("Cache proof must not override this decision") }
        assertTrue(needsPageRaster(4096, 4095, 720, null, unexpected) { 1440 })
        assertTrue(needsPageRaster(1024, budget, 720, false, unexpected) { 1440 })
        assertFalse(needsPageRaster(1024, budget, 720, true, unexpected) { 1440 })
        assertFalse(needsPageRaster(1024, budget, 1440, null, unexpected) { 720 })
        assertFalse(needsPageRaster(36 * 1024 * 1024, budget, 720, null, unexpected) { 1440 })
    }

    @Test fun decoderOrientedDimensionsAndExistingPixelLimitsDefineTheCeiling() {
        for ((width, height) in listOf(640 to 480, 480 to 640, 4000 to 4000, 200 to 20000)) {
            val bitmap = Any()
            val size = PageSize.fit(width, height, minOf(4096, width))
            assertTrue(size.height <= 8192 && size.width.toLong() * size.height <= 8_000_000)
            val proof = requireNotNull(SavedImageRaster.atCeiling(bitmap, width, height, size.width, size.height))
            assertTrue(proof.matches(bitmap, size.width, size.height, 4096))
            assertNull(SavedImageRaster.atCeiling(bitmap, width, height, size.width - 1, size.height))
            if (size.width != size.height) assertFalse(proof.matches(bitmap, size.height, size.width, 4096))
        }
    }
}
