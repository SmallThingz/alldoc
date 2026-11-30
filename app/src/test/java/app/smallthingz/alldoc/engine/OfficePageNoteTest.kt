package app.smallthingz.alldoc.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class OfficePageNoteTest {
    private val baseNote = "Visual slide; font substitution; playback/animation not rendered"
    private val approximation = "Some path gradient geometry is approximated"
    private fun info() = DocumentInfo("Deck", "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "PPTX", 3, true, "VISUAL_BEST_EFFORT")

    @Test fun laterSlideAndRegionNotesAddOnlyNewClauses() {
        val first = info().withPageNote(baseNote)
        val later = first.withPageNote("$baseNote; $approximation")
        assertEquals(listOf(baseNote, approximation), later.warnings)
        assertSame(later, later.withPageNote("$baseNote; $approximation"))
        assertSame(later, later.withPageNote(approximation))
        assertEquals(first.copy(warnings = later.warnings), later)
    }

    @Test fun combinedInitialNoteAndWhitespaceRemainDistinctAcrossRegions() {
        val initial = info().copy(warnings = listOf("Existing import warning"))
            .withPageNote("$baseNote; $approximation")
        assertSame(initial, initial.withPageNote(" ; $approximation ; $baseNote; $approximation; "))
        assertSame(initial, initial.withPageNote(" ; "))
        assertEquals(listOf("Existing import warning", "$baseNote; $approximation", "Another limitation"),
            initial.withPageNote("$baseNote; Another limitation; $approximation").warnings)
    }
}
