package app.smallthingz.alldoc.ui

import android.graphics.RectF
import app.smallthingz.alldoc.engine.PageRegion
import app.smallthingz.alldoc.state.ViewportState
import org.junit.Assert.*
import org.junit.Test

class NativePageRenderGeometryTest {
    @Test fun visibleDetailUsesUncroppedSourceCoordinatesAtEveryRotation() {
        val source = RectF(.1f, .2f, .7f, 1.8f)
        val visible = RectF(0f, 0f, 800f, 600f)
        for (rotation in 0..3) {
            val geometry = NativePageGeometry(source, 400f, 300f, 4000f, rotation, 2f)
            val region = requireNotNull(nativePageVisibleRegion(1000, 2000, geometry, visible))
            assertEquals(.4f, (region.left + region.right) / 2f, .00001f)
            assertEquals(.5f, (region.top + region.bottom) / 2f, .00001f)
            assertEquals(if (rotation % 2 == 0) 800 else 600, region.width)
            assertEquals(if (rotation % 2 == 0) 600 else 800, region.height)
            val topLeft = geometry.itemAt(region.left, region.top * 2f)
            val bottomRight = geometry.itemAt(region.right, region.bottom * 2f)
            assertEquals(0f, minOf(topLeft.x, bottomRight.x), .001f)
            assertEquals(800f, maxOf(topLeft.x, bottomRight.x), .001f)
            assertEquals(0f, minOf(topLeft.y, bottomRight.y), .001f)
            assertEquals(600f, maxOf(topLeft.y, bottomRight.y), .001f)
        }
    }

    @Test fun deeperZoomShrinksTheSourceRegionWithoutGrowingItsBitmap() {
        for (zoom in listOf(2f, 8f, 16f, 32f)) {
            val height = 2000f * zoom
            val geometry = requireNotNull(nativeCanonicalPageGeometry(RectF(0f, 0f, 1f, 1f), 2f,
                1000f, height, ViewportState(zoom = zoom), false, 0f))
            val visible = RectF(0f, height / 2f - 1000f, 1000f, height / 2f + 1000f)
            val region = requireNotNull(nativePageVisibleRegion(1000, 2000, geometry, visible))
            assertEquals(1000, region.width)
            assertEquals(2000, region.height)
            assertEquals(1f / zoom, region.widthFraction, .00001f)
            assertEquals(1f / zoom, region.heightFraction, .00001f)
        }
    }

    @Test fun presentationLetterboxesAndAlreadySharpPixelsRequestNoExtraRaster() {
        val geometry = requireNotNull(nativeCanonicalPageGeometry(RectF(0f, 0f, 1f, 1f), .5f,
            1000f, 600f, ViewportState(), true, 16f))
        assertEquals(1000f, geometry.scale, 0f)
        assertNull(nativePageVisibleRegion(500, 250, geometry, RectF(0f, 0f, 1000f, 40f)))
        assertNull(nativePageVisibleRegion(500, 250, geometry, RectF(0f, 560f, 1000f, 600f)))
        val region = requireNotNull(nativePageVisibleRegion(500, 250, geometry, RectF(0f, 0f, 1000f, 600f)))
        assertEquals(PageRegion(0f, 0f, 1f, 1f, 1000, 500), region)
        assertNull(nativePageVisibleRegion(500, 250, geometry.copy(scale = 500f), RectF(0f, 0f, 1000f, 600f)))
    }

    @Test fun regionDimensionsRespectBothEdgeAndAreaBounds() {
        val geometry = NativePageGeometry(RectF(0f, 0f, 1f, 2f), 0f, 0f, 32000f, 0, 2f)
        for (visible in listOf(RectF(-20000f, -20000f, 20000f, 20000f),
            RectF(-20000f, -50f, 20000f, 50f), RectF(-50f, -20000f, 50f, 20000f))) {
            val region = requireNotNull(nativePageVisibleRegion(1000, 2000, geometry, visible))
            assertTrue(region.width in 1..PageRegion.MAX_EDGE)
            assertTrue(region.height in 1..PageRegion.MAX_EDGE)
            assertTrue(region.width.toLong() * region.height <= PageRegion.MAX_PIXELS)
            assertTrue(region.left >= 0f && region.top >= 0f && region.right <= 1f && region.bottom <= 1f)
        }
    }

    @Test fun sharedTransformRetainsCropAndClampedCrossAxisCenter() {
        val crop = RectF(100f / 700f, 200f / 1400f, 1f, 1f)
        for (horizontal in listOf(false, true)) for (rotation in 0..3) {
            val geometry = requireNotNull(nativeCanonicalPageGeometry(crop, 2f, 1200f, 2400f,
                ViewportState(zoom = 8f, centerX = .8f, centerY = .2f, rotation = rotation), horizontal, 16f))
            for ((x, y) in listOf(100f to 200f, 400f to 800f, 700f to 1400f)) {
                val item = geometry.itemAt(x / 700f, y / 700f)
                val restored = geometry.sourceAt(item.x, item.y)
                assertEquals(x, restored.x * 700f, .001f)
                assertEquals(y, restored.y * 700f, .001f)
            }
        }
        val panned = requireNotNull(nativeCanonicalPageGeometry(RectF(0f, 0f, 1f, 1f), 2f,
            600f, 2400f, ViewportState(zoom = 2f, centerX = .75f), false, 0f))
        assertEquals(12f, panned.scale / 100f, 0f)
        assertEquals(75f, panned.sourceAt(300f, 1200f).x * 100f, .00001f)
    }
    @Test fun canonicalSearchPoseAtFitChangesOnlyStoredCrossAxisNotDrawnHit() {
        for (horizontal in listOf(false, true)) for (rotation in 0..3) {
            val requested = ViewportState(centerX = .56166667f, centerY = .83f, rotation = rotation)
            checkCanonicalSearchPose(requested, horizontal, mustCenter = true)
        }
    }

    @Test fun canonicalSearchPoseRetainsAdmissibleZoomedPansExactly() {
        for (horizontal in listOf(false, true)) for (rotation in 0..3) {
            val requested = ViewportState(zoom = 4f, centerX = .56166667f, centerY = .61f, rotation = rotation)
            val canonical = checkCanonicalSearchPose(requested, horizontal, mustCenter = false)
            assertEquals("An admissible pan must keep its exact stored pose", requested, canonical)
        }
    }

    @Test fun canonicalSearchPoseClampsZoomedEdgeWithoutMovingDrawnHit() {
        for (horizontal in listOf(false, true)) for (rotation in 0..3) for (edge in listOf(0f, 1f)) {
            val requested = ViewportState(zoom = 4f, centerX = edge, centerY = edge, rotation = rotation)
            val canonical = checkCanonicalSearchPose(requested, horizontal, mustCenter = false)
            assertNotEquals("Unreachable edge must be normalized", requested, canonical)
        }
    }

    private fun checkCanonicalSearchPose(requested: ViewportState, horizontal: Boolean,
        mustCenter: Boolean): ViewportState {
        val crop = RectF(.1f, .2f, .9f, .8f)
        // Choose equal rotated extents so both orientations exercise genuine 4x cross-axis pans.
        val aspect = 1f
        val width = if (horizontal) 1000f * requested.zoom else 1000f
        val height = if (horizontal) 1000f else 1000f * requested.zoom
        fun geometry(pose: ViewportState) = requireNotNull(nativeCanonicalPageGeometry(
            crop, aspect, width, height, pose, horizontal, 16f, originY = 23f))
        val before = geometry(requested)
        val canonical = nativePageCanonicalCrossPose(requested, before,
            if (horizontal) height else width, horizontal)
        val after = geometry(canonical)
        val crossIsY = (requested.rotation % 2 != 0) != horizontal
        if (mustCenter) assertEquals(.5f, if (crossIsY) canonical.centerY else canonical.centerX, 0f)
        assertEquals(if (crossIsY) requested.centerX else requested.centerY,
            if (crossIsY) canonical.centerX else canonical.centerY, 0f)
        assertEquals(requested.zoom, canonical.zoom, 0f)
        assertEquals(requested.rotation, canonical.rotation)
        assertEquals(before.source, after.source)
        assertEquals(before.scale, after.scale, 0f)
        // Authored hit and crop extremes must retain the drawn transform, including reversed axes.
        for (x in listOf(crop.left, .56166667f, crop.right))
            for (y in listOf(crop.top, .61f, crop.bottom)) {
                val oldPoint = before.itemAt(x, y * before.fullHeight)
                val newPoint = after.itemAt(x, y * after.fullHeight)
                assertEquals(oldPoint.x, newPoint.x, .001f)
                assertEquals(oldPoint.y, newPoint.y, .001f)
            }
        assertEquals("Normalization must be idempotent", canonical,
            nativePageCanonicalCrossPose(canonical, after, if (horizontal) height else width, horizontal))
        return canonical
    }

}
