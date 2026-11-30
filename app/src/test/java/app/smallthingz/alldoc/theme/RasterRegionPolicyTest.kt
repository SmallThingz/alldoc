package app.smallthingz.alldoc.theme

import org.junit.Assert.*
import org.junit.Test

class RasterRegionPolicyTest {
    @Test fun completeBoundsAndImageAbsenceSurviveKeepAndDimWithoutGuessing() {
        for (mode in ReadingMode.entries.filter { it != ReadingMode.INVERT }) {
            for (policy in listOf(ImageTreatment.KEEP, ImageTreatment.DIM)) {
                val settings = ThemeSettings(mode, policy)
                assertEquals("$settings known none", emptyList<RasterRegion>(), RasterRegion.forTheme(emptyList(), settings))
                assertNull("$settings unknown", RasterRegion.forTheme(null, settings))
                for (image in listOf(RasterRegion(0f, 0f, 1f, 1f), RasterRegion(.2f, .2f, .8f, .8f)))
                    assertEquals("$settings complete image", listOf(image), RasterRegion.forTheme(listOf(image), settings))
            }
        }
    }

    @Test fun invalidOrIncompleteImageMetadataNeverBecomesImageAbsence() {
        val invalid = listOf(
            listOf(RasterRegion(Float.NaN, 0f, 1f, 1f)),
            listOf(RasterRegion(0f, 0f, Float.POSITIVE_INFINITY, 1f)),
            listOf(RasterRegion(-.1f, 0f, .8f, 1f)),
            listOf(RasterRegion(0f, 0f, 1.1f, 1f)),
            listOf(RasterRegion(.8f, 0f, .2f, 1f)),
            listOf(RasterRegion(0f, .5f, 1f, .5f)),
            List(RasterRegion.LIMIT + 1) { RasterRegion(0f, 0f, 1f, 1f) },
        )
        for (policy in ImageTreatment.entries) for (regions in invalid)
            assertNull("Invalid metadata under $policy", RasterRegion.forTheme(regions, ThemeSettings(ReadingMode.ADAPTIVE, policy)))
    }

    @Test fun admittedHintsAreValidatedSnapshotsWhileRecolorAndInvertRemainUnhinted() {
        val image = RasterRegion(.1f, .2f, .8f, .9f)
        for (policy in listOf(ImageTreatment.AUTO, ImageTreatment.KEEP, ImageTreatment.DIM)) {
            val input = mutableListOf(image)
            val result = requireNotNull(RasterRegion.forTheme(input, ThemeSettings(ReadingMode.ADAPTIVE, policy)))
            input.clear()
            assertEquals(listOf(image), result)
            try {
                (result as MutableList<RasterRegion>).clear()
                fail("Snapshot must be immutable")
            } catch (_: UnsupportedOperationException) { }
        }
        for (regions in listOf(null, emptyList(), listOf(image))) {
            assertNull(RasterRegion.forTheme(regions, ThemeSettings(ReadingMode.ADAPTIVE, ImageTreatment.RECOLOR)))
            for (policy in ImageTreatment.entries)
                assertNull(RasterRegion.forTheme(regions, ThemeSettings(ReadingMode.INVERT, policy)))
        }
    }
}
