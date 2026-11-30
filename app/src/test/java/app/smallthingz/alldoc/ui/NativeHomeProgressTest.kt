package app.smallthingz.alldoc.ui

import androidx.paging.LoadState
import app.smallthingz.alldoc.sources.LibraryScanPhase
import app.smallthingz.alldoc.sources.LibraryScanProgress
import app.smallthingz.alldoc.state.DocumentMetadata
import app.smallthingz.alldoc.state.DocumentState
import app.smallthingz.alldoc.state.DocumentViewMode
import app.smallthingz.alldoc.state.StoredDocument
import app.smallthingz.alldoc.state.FixedPageFormat
import app.smallthingz.alldoc.state.FixedPageTotal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeHomeProgressTest {
    @Test fun savedPdfAndSlidesUseTheirOwnUnitsWithoutInventingTotals() {
        assertEquals("Saved page 10", nativeSavedPage(document("guide.pdf", "application/pdf", 9))?.label)
        assertEquals("Saved slide 3", nativeSavedPage(document("deck.pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation", 2))?.label)
        assertNull(nativeSavedPage(document("book.xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", 2))?.label)
    }

    @Test fun onlyPositionedOdpShowsAuthoredSlideProgress() {
        val fallback = document("deck.odp", "application/vnd.oasis.opendocument.presentation", 1)
        assertNull(nativeSavedPage(fallback))
        val positioned = fallback.copy(fixedPageTotal = FixedPageTotal(FixedPageFormat.ODP, 4))
        assertEquals(NativeSavedPage("Saved slide 2 of 4", .5f), nativeSavedPage(positioned))
        assertEquals(nativeSavedPage(positioned), nativeSavedPage(positioned, "alias.odp", null))
        assertNull(nativeSavedPage(positioned, "alias.pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation"))
        assertNull(nativeSavedPage(positioned.copy(fixedPageTotal = FixedPageTotal(FixedPageFormat.PPTX, 4))))
        val flatMime = "application/vnd.oasis.opendocument.presentation-flat-xml"
        val flat = document("deck.fodp", flatMime, 1).copy(fixedPageTotal = FixedPageTotal(FixedPageFormat.FODP, 4))
        assertEquals(NativeSavedPage("Saved slide 2 of 4", .5f), nativeSavedPage(flat))
        assertEquals(nativeSavedPage(flat), nativeSavedPage(flat, "alias.fodp", null))
        assertNull(nativeSavedPage(flat, "alias.odp", fallback.metadata.mimeType))
    }

    @Test fun savedWordPageDoesNotRequireOrInventALayoutDenominator() {
        val word = document("guide.docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", 6)
        assertEquals("Saved page 7", nativeSavedPage(word)?.label)
        assertEquals("Saved page 7", nativeSavedPage(word, "alias.docx", null)?.label)
        assertNull(nativeSavedPage(word)?.fraction)
        assertNull(nativeSavedPage(word, "alias.docx", null)?.fraction)
        val fallback = document("legacy.doc", "application/msword", 2)
        assertEquals("Saved page 3", nativeSavedPage(fallback)?.label)
        assertNull(nativeSavedPage(fallback)?.fraction)
    }

    @Test fun savedWordPageRejectsTextModeAndAnotherInterpretationsTotal() {
        val word = document("guide.docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", 6)
        assertNull(nativeSavedPage(word.copy(state = word.state.copy(mode = DocumentViewMode.TEXT)))?.label)
        assertNull(nativeSavedPage(word.copy(state = word.state.copy(visiblePage = -1)))?.label)
        val textInterpretation = nativeHomeFormat(word.title, "text/plain", word.hash)
        assertEquals(NativeHomeFormat.TEXT, textInterpretation)
        assertNull(nativeSavedPage(word, "alias.pdf", "text/plain")?.label)
        assertNull(nativeSavedPage(word.copy(fixedPageTotal = FixedPageTotal(FixedPageFormat.PDF, 20)))?.label)
        assertNull(nativeSavedPage(word.copy(fixedPageTotal = FixedPageTotal(FixedPageFormat.PPTX, 20)))?.label)
        assertNull(nativeSavedPage(word.copy(fixedPageTotal = FixedPageTotal(FixedPageFormat.PDF, 20)))?.fraction)
    }

    @Test fun textPositionAndInvalidPageDoNotBecomePageProgress() {
        val pdf = document("guide.pdf", "application/pdf", 9)
        assertNull(nativeSavedPage(pdf.copy(state = pdf.state.copy(mode = DocumentViewMode.TEXT)))?.label)
        assertNull(nativeSavedPage(pdf.copy(state = pdf.state.copy(visiblePage = -1)))?.label)
        assertEquals("Saved page 2147483648", nativeSavedPage(pdf.copy(state = pdf.state.copy(visiblePage = Int.MAX_VALUE)))?.label)
    }

    @Test fun sameBytesWithAnotherDisplayedInterpretationDoNotBorrowPagePosition() {
        val pdf = document("guide.pdf", "application/pdf", 9)
        assertEquals("Saved page 10", nativeSavedPage(pdf, "alias.pdf", null)?.label)
        val textInterpretation = nativeHomeFormat("guide.pdf", "text/plain", pdf.hash)
        assertEquals(NativeHomeFormat.TEXT, textInterpretation)
        assertNull(nativeSavedPage(pdf, "alias.pdf", "text/plain")?.label)
        assertNull(nativeSavedPage(pdf, "alias.pptx", null)?.label)
    }

    @Test fun knownFixedTotalShowsFractionOnlyForItsValidSavedInterpretation() {
        val unknown = document("guide.pdf", "application/pdf", 9)
        assertNull(nativeSavedPage(unknown)?.fraction)
        val pdf = unknown.copy(fixedPageTotal = FixedPageTotal(FixedPageFormat.PDF, 20))
        assertEquals("Saved page 10 of 20", nativeSavedPage(pdf)?.label)
        assertEquals(0.5f, requireNotNull(nativeSavedPage(pdf)?.fraction), 0f)
        assertNull(nativeSavedPage(pdf, "alias.pdf", "text/plain")?.fraction)
        assertNull(nativeSavedPage(pdf.copy(fixedPageTotal = FixedPageTotal(FixedPageFormat.PPTX, 20)))?.fraction)
        val legacy = pdf.copy(state = pdf.state.copy(visiblePage = null))
        assertNull(nativeSavedPage(legacy)?.label)
        assertNull(nativeSavedPage(legacy)?.fraction)
        val stale = pdf.copy(state = pdf.state.copy(visiblePage = 20))
        assertNull(nativeSavedPage(stale)?.label)
        assertNull(nativeSavedPage(stale)?.fraction)
        val otherInterpretation = pdf.copy(metadata = pdf.metadata.copy(title = "deck.pptx"))
        assertNull(nativeSavedPage(otherInterpretation)?.label)
        assertNull(nativeSavedPage(otherInterpretation, "alias.pptx", null)?.fraction)
    }

    @Test fun filenameOnlyPdfKeepsItsLabelWithoutAMimeConfirmedTotal() {
        val pdf = document("guide.pdf", "application/octet-stream", 2)
            .copy(fixedPageTotal = FixedPageTotal(FixedPageFormat.PDF, 10))
        assertEquals(NativeSavedPage("Saved page 3", null), nativeSavedPage(pdf))
    }

    @Test fun scanSummaryDoesNotCallProcessedLocationsUniqueDocuments() {
        val finished = app.smallthingz.alldoc.sources.LibraryScanProgress(visited = 5390, indexed = 1681,
            complete = true, phase = app.smallthingz.alldoc.sources.LibraryScanPhase.FINISHED)
        assertNull(nativeHomeScanStatus(false, finished))
        assertNull(nativeHomeScanStatus(false, finished.copy(indexed = 864)))
        assertEquals("Scan complete · 5390 file entries seen · 2 skipped",
            nativeHomeScanStatus(false, finished.copy(skipped = 2)))
        assertEquals("Scan incomplete · 5390 file entries seen · 2 skipped",
            nativeHomeScanStatus(false, finished.copy(complete = false, skipped = 2)))
    }

    @Test fun activeAndStoppedScanSummaryRetainsItsActualPhase() {
        val progress = app.smallthingz.alldoc.sources.LibraryScanProgress(visited = 111, indexed = 0)
        assertEquals("Discovering documents · 1 file entry seen", nativeHomeScanStatus(true, progress.copy(visited = 1)))
        assertEquals("Discovering documents · 0 file entries seen", nativeHomeScanStatus(true, progress.copy(visited = 0)))
        assertEquals("Discovering documents · 111 file entries seen", nativeHomeScanStatus(true, progress))
        assertEquals("Verifying indexed documents · 111 file entries seen", nativeHomeScanStatus(true,
            progress.copy(phase = app.smallthingz.alldoc.sources.LibraryScanPhase.VERIFYING)))
        assertEquals("Indexing documents · 111 file entries seen", nativeHomeScanStatus(true,
            progress.copy(phase = app.smallthingz.alldoc.sources.LibraryScanPhase.INDEXING)))
        assertEquals("Scan stopped · 111 file entries seen", nativeHomeScanStatus(false, progress))
    }

    @Test fun scanStatusIgnoresOnlyUnshownWorkCounters() {
        val start = LibraryScanProgress(visited = 5447, phase = LibraryScanPhase.VERIFYING)
        val pulses = (1L..8L).map { count -> start.copy(discovered = count, indexed = count, verified = count,
            changes = count, changed = true) }
        assertEquals(8, (listOf(start) + pulses).zipWithNext().count { (old, next) -> old != next })
        assertEquals(0, (listOf(start) + pulses).zipWithNext().count { (old, next) -> !sameNativeHomeScanStatus(old, next) })
        assertTrue(pulses.all { nativeHomeScanStatus(true, it) == nativeHomeScanStatus(true, start) })
        assertTrue(pulses.all { nativeHomeScanStatus(false, it) == nativeHomeScanStatus(false, start) })
        val indexing = pulses.last().copy(phase = LibraryScanPhase.INDEXING)
        val changedText = listOf(indexing, start.copy(visited = 5448), start.copy(skipped = 1),
            start.copy(phase = LibraryScanPhase.FINISHED), null)
        assertTrue(changedText.none { sameNativeHomeScanStatus(start, it) })
        val finished = start.copy(phase = LibraryScanPhase.FINISHED)
        assertFalse(sameNativeHomeScanStatus(finished, finished.copy(complete = true)))
        assertTrue(sameNativeHomeScanStatus(null, null))
    }

    @Test fun populatedScanCoalescesBothNonErrorRefreshDirections() {
        val failure = LoadState.Error(IllegalStateException("Owned refresh failure"))
        val states = listOf(LoadState.Loading, LoadState.NotLoading(false), LoadState.NotLoading(true), failure)
        for (old in states) for (next in states) {
            val nonError = old !== failure && next !== failure
            assertEquals(nonError, reusableLibraryRefreshWhileScanning(true, true, true, old, next))
            assertFalse(reusableLibraryRefreshWhileScanning(false, true, true, old, next))
            assertFalse(reusableLibraryRefreshWhileScanning(true, false, true, old, next))
            assertFalse(reusableLibraryRefreshWhileScanning(true, true, false, old, next))
        }
    }

    private fun document(title: String, mimeType: String, page: Int) = StoredDocument(
        hash = "known-content-hash",
        metadata = DocumentMetadata(title = title, mimeType = mimeType, sizeBytes = 1L),
        state = DocumentState(page = 1, visiblePage = page, mode = DocumentViewMode.PAGES),
        lastOpenedAt = 1L,
    )
}
