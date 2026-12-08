package app.smallthingz.alldoc.ui

import org.junit.Assert.*
import org.junit.Test

class NativeLibraryQuerySelectionTest {
    @Test fun restoresLibraryAndFolderSelectionsIndependently() {
        val sections = LibraryQuerySelections()
        val library = NativeLibraryQuerySnapshot("report", 4, 1)
        val folder = NativeLibraryQuerySnapshot("report", 0, 2)
        sections.begin(false).finish(library)
        val firstFolder = sections.begin(true)
        assertNull(firstFolder.selection)
        firstFolder.finish(folder)
        val nextLibrary = sections.begin(false)
        assertEquals(library, nextLibrary.selection)
        nextLibrary.finish(null)
        assertEquals(folder, sections.begin(true).selection)
        assertNull(sections.begin(false).selection)
    }

    @Test fun retiringAnOlderFieldCannotReplaceTheNewSelection() {
        val sections = LibraryQuerySelections()
        val old = sections.begin(false)
        val newer = sections.begin(false)
        assertFalse(old.isCurrent())
        old.finish(null)
        assertTrue(newer.isCurrent())
        val accepted = NativeLibraryQuerySnapshot("report", 1, 5)
        newer.finish(accepted)
        old.finish(NativeLibraryQuerySnapshot("report", 6, 6))
        old.finish(null)
        assertEquals(accepted, sections.begin(false).selection)
    }

    @Test fun restoresOnlyTheExactTextAndValidUtf16Endpoints() {
        val text = "A😀B"
        val saved = NativeLibraryQuerySnapshot(text, 3, 1)
        assertTrue(saved.matches(StringBuilder(text)))
        assertTrue(saved.copy(start = 4, end = 4).matches(text))
        assertFalse(saved.matches("A😀C"))
        assertFalse(saved.matches(text + " "))
        assertFalse(saved.copy(start = -1).matches(text))
        assertFalse(saved.copy(end = 5).matches(text))
    }
}
