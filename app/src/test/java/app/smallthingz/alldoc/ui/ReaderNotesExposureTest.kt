package app.smallthingz.alldoc.ui

import org.junit.Assert.*
import org.junit.Test

class ReaderNotesExposureTest {
    @Test fun hidingDockReclaimsNotesSpaceWithoutGrowingReader() {
        val shown = readerNotesExposure(true, 104, 104)
        val hidden = readerNotesExposure(true, 104, 0)
        assertEquals(ReaderNotesExposure(104, 0), shown)
        assertEquals(ReaderNotesExposure(0, 104), hidden)
        val window = 900
        val notesBody = 180
        assertEquals(window - notesBody - shown.extraHeight - shown.columnBottom,
            window - notesBody - hidden.extraHeight - hidden.columnBottom)
    }

    @Test fun visibilityReversalHasNoCumulativeHeightDrift() {
        val baseNotes = 173
        var height = baseNotes
        var oldExposure = 0
        for (bottom in listOf(96, 0, 96, 24, 0, 96)) {
            val next = readerNotesExposure(true, 96, bottom)
            height = height - oldExposure + next.extraHeight
            oldExposure = next.extraHeight
            assertEquals("Notes plus column reservation must keep the reader boundary fixed",
                baseNotes + 96, height + next.columnBottom)
        }
    }

    @Test fun physicalObstructionRemainsOutsideNotes() {
        assertEquals(ReaderNotesExposure(32, 72), readerNotesExposure(true, 104, 32))
        // With IME, the stable reservation also includes the dock clearance. Only
        // that clearance is reclaimed; the keyboard remains outside the Notes pane.
        assertEquals(ReaderNotesExposure(320, 72), readerNotesExposure(true, 392, 320))
    }

    @Test fun landscapeOrClosedNotesOwnNoPortraitStrip() {
        assertEquals(ReaderNotesExposure(0, 0), readerNotesExposure(false, 104, 0))
        assertEquals(ReaderNotesExposure(0, 0), readerNotesExposure(false, 392, 320))
    }

    @Test fun outOfRangeObstructionCannotCreateNegativeExposure() {
        assertEquals(ReaderNotesExposure(48, 0), readerNotesExposure(true, 48, 96))
        assertEquals(ReaderNotesExposure(0, 0), readerNotesExposure(true, 0, 0))
        for (bad in listOf(-1 to 0, 0 to -1)) {
            try {
                readerNotesExposure(true, bad.first, bad.second)
                fail("Negative inset must fail")
            } catch (_: IllegalArgumentException) { }
        }
    }
}
