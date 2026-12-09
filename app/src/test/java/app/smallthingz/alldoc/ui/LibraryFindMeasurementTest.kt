package app.smallthingz.alldoc.ui

import org.junit.Assert.*
import org.junit.Test

class LibraryFindMeasurementTest {
    @Test fun compactSlotMeasuresTheWrappedActionOnlyWhileIdle() {
        for (width in listOf(48, 96, 175)) {
            assertTrue(measureLibraryFind(width, 48, 128, true))
            assertFalse(measureLibraryFind(width, 48, 128, false))
        }
    }

    @Test fun clippedTargetIsNeverReservedAndInlineTargetIsAlwaysReserved() {
        for (idle in listOf(false, true)) {
            assertFalse(measureLibraryFind(47, 48, 128, idle))
            assertTrue(measureLibraryFind(176, 48, 128, idle))
        }
    }
}
