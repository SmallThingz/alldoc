package app.smallthingz.alldoc.ui

import android.graphics.RectF
import app.smallthingz.alldoc.engine.PageRegion
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class NativePageVisibleRegionTest {
    private fun visible(width: Float, height: Float, scale: Float): PageRegion? {
        val geometry = NativePageGeometry(RectF(0f, 0f, 1f, 1f), 0f, 0f, scale * 1000f, 0, 1f)
        return nativePageVisibleRegion(1000, 1000, geometry, RectF(0f, 0f, width, height))
    }

    private fun assertUniform(region: PageRegion) {
        val expectedHeight = region.width * region.heightFraction.toDouble() / region.widthFraction
        assertTrue("A detail surface must retain the source aspect: $region", abs(expectedHeight - region.height) <= .501)
        assertTrue(region.width in 1..PageRegion.MAX_EDGE && region.height in 1..PageRegion.MAX_EDGE)
        assertTrue(region.width.toLong() * region.height <= PageRegion.MAX_PIXELS)
    }

    @Test fun fractionalNarrowStripUsesOneScaleForBothAxes() {
        val region = requireNotNull(visible(1.2f, 2000.2f, 10f))
        assertEquals(2, region.width)
        assertUniform(region)
        assertTrue("The thin strip can be oversampled within the same bounded output", region.height > 3000)
    }

    @Test fun edgeAndPixelCapsKeepUniformNativeGeometry() {
        assertUniform(requireNotNull(visible(514f, 5000f, 20f)))
        assertUniform(requireNotNull(visible(5000f, 5000f, 20f)))
        assertNull("No one-pixel raster can retain an extreme strip's aspect within 4096", visible(.1f, 2000f, 10f))
        assertNull(visible(2000f, .1f, 10f))
    }

    @Test fun nonFiniteGeometryDoesNotEscapeTheLayoutCallback() {
        val source = RectF(0f, 0f, 1f, 1f)
        val geometry = NativePageGeometry(source, Float.NaN, 0f, 2000f, 0, 1f)
        assertNull(nativePageVisibleRegion(1000, 1000, geometry, RectF(0f, 0f, 1000f, 1000f)))
        assertNull(nativePageVisibleRegion(1000, 1000, geometry.copy(centerX = 0f), RectF(0f, 0f, Float.NaN, 100f)))
    }
}
