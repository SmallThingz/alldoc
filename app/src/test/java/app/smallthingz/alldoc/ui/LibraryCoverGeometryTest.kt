package app.smallthingz.alldoc.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class LibraryCoverGeometryTest {
    @Test fun nativePresentationRoutesHaveStableLandscapeSlotsBeforeTheirBitmapLoads() {
        for (extension in listOf("pptx", "pptm", "ppsx", "ppsm", "potx", "potm"))
            assertEquals(extension, 16f / 9f, libraryCoverAspect("Slides.$extension", null), 0f)
        assertEquals(16f / 9f, libraryCoverAspect("download", "application/vnd.openxmlformats-officedocument.presentationml.presentation"), 0f)
    }
    @Test fun legacyTextAndOtherDocumentPreviewsKeepPortraitSlots() {
        for (extension in listOf("ppt", "pps", "pot", "pdf", "docx", "odt", "xlsx", "odp"))
            assertEquals(extension, .75f, libraryCoverAspect("Document.$extension", null), 0f)
        assertEquals(.75f, libraryCoverAspect(null, null), 0f)
    }
    @Test fun supportedFilenameRouteTakesPrecedenceOverProvisionalMimeLikeTheRenderer() {
        assertEquals(.75f, libraryCoverAspect("Legacy.pps", "application/vnd.openxmlformats-officedocument.presentationml.presentation"), 0f)
        assertEquals(16f / 9f, libraryCoverAspect("Deck.PPTX", "application/octet-stream"), 0f)
    }
    @Test fun verifiedRawPresentationUsesItsPortraitTextSlotAndAnchorAspect() {
        val hash = "a".repeat(64)
        for (extension in listOf("pptx", "pptm", "ppsx", "ppsm", "potx", "potm"))
            assertEquals(extension, .75f, libraryCoverAspect("Raw.$extension", "text/plain", hash), 0f)
    }
    @Test fun provisionalPlainHintDoesNotOverrideNativeSlotOrVerifiedRichMode() {
        assertEquals(16f / 9f, libraryCoverAspect("Deck.pptx", "text/plain"), 0f)
        assertEquals(16f / 9f, libraryCoverAspect("Deck.pptx",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation", "b".repeat(64)), 0f)
        assertEquals(.75f, libraryCoverAspect("Notes.txt", "text/plain", "c".repeat(64)), 0f)
    }

}
