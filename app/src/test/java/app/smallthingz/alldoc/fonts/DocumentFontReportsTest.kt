package app.smallthingz.alldoc.fonts

import org.junit.Assert.*
import org.junit.Test

class DocumentFontReportsTest {
    @Test fun exactMatchesRequireTypedFaceAndKnownUnsynthesizedResolution() {
        val usage = usage(listOf(face("  CaRlItO ", resolved = "carlito", resolvedStyle = "Unrelated display label",
            familyMatch = DocumentFontFamilyMatch.EXACT_NAME, faceMatch = DocumentFontFaceMatch.EXACT_ATTRIBUTES)))
        val (report, requests) = documentFontReport(usage, "snapshot", "Owned document")
        assertEquals("snapshot", report.snapshotId)
        assertEquals("Owned document", report.title)
        assertEquals(DocumentFontReportStatus.AVAILABLE, report.status)
        assertTrue(report.missingFaces.isEmpty())
        assertTrue(requests.isEmpty())
        assertEquals("Fonts reported for page 3. Other pages may use additional fonts.", report.reportSummary)
        assertEquals("Some individual characters or symbols may use fonts that are not listed here.", report.detail)
        assertEquals("Page 3 · font report", report.compactDetail)
    }

    @Test fun knownSubstitutionsAreRequestableButUnknownObservationsAreNot() {
        val observations = listOf(
            face("Calibri", resolved = "Carlito", synthesizedBold = null, synthesizedItalic = null,
                familyMatch = DocumentFontFamilyMatch.SUBSTITUTE),
            face("Synthesized", synthesizedBold = true),
            face("Unknown synthesis", synthesizedItalic = null, familyMatch = DocumentFontFamilyMatch.EXACT_NAME,
                faceMatch = DocumentFontFaceMatch.EXACT_ATTRIBUTES),
            face("Weight mismatch", resolvedWeight = 700, faceMatch = DocumentFontFaceMatch.SYNTHESIZED_OR_DIFFERENT),
            face("Slant mismatch", resolvedItalic = true, faceMatch = DocumentFontFaceMatch.SYNTHESIZED_OR_DIFFERENT),
            face("Unknown resolution", resolved = ""),
            face("Labels agree only"),
            face("Native alias", familyMatch = DocumentFontFamilyMatch.ALIAS, faceMatch = DocumentFontFaceMatch.EXACT_ATTRIBUTES),
            face("Unproven mismatch", resolved = "Another family"),
            face("Invalid request weight", weight = 0, synthesizedBold = true),
        )
        val (report, requests) = documentFontReport(usage(observations), "snapshot", "Owned document")
        val byFamily = report.missingFaces.associateBy { it.requestedFamily }
        for (family in listOf("Calibri", "Synthesized", "Weight mismatch", "Slant mismatch")) {
            val row = requireNotNull(byFamily[family])
            assertEquals(family, DocumentFontMatch.SUBSTITUTE, row.match)
            assertEquals(DocumentFontRequest(family, 400, false), requests[row.id])
            assertNull("Catalog offers are not invented by the report", row.downloadMatch)
        }
        for (family in listOf("Unknown synthesis", "Unknown resolution", "Labels agree only", "Native alias", "Unproven mismatch")) {
            val row = requireNotNull(byFamily[family])
            assertEquals(family, DocumentFontMatch.UNKNOWN, row.match)
            assertFalse(requests.containsKey(row.id))
        }
        val invalid = requireNotNull(byFamily["Invalid request weight"])
        assertEquals(DocumentFontMatch.SUBSTITUTE, invalid.match)
        assertFalse("A missing typed request is not guessed", requests.containsKey(invalid.id))
    }

    @Test fun duplicateObservationsGroupByTypedRequestAndKeepStableIdsAndResolvedLabels() {
        val exact = face("Calibri", familyMatch = DocumentFontFamilyMatch.EXACT_NAME, faceMatch = DocumentFontFaceMatch.EXACT_ATTRIBUTES)
        val regular = face("Calibri", resolved = "Carlito", resolvedStyle = "Regular", familyMatch = DocumentFontFamilyMatch.SUBSTITUTE)
        val alternate = face("  CALIBRI  ", resolved = "Noto Sans", resolvedStyle = "Book", familyMatch = DocumentFontFamilyMatch.SUBSTITUTE)
        val bold = face("Calibri", weight = 700, resolved = "Carlito", resolvedStyle = "Bold", resolvedWeight = 700, familyMatch = DocumentFontFamilyMatch.SUBSTITUTE)
        val unknown = regular.copy(resolvedFamily = "Other", resolvedStyle = "Medium", familyMatch = DocumentFontFamilyMatch.UNKNOWN)
        val observations = listOf(regular, exact, alternate, regular, bold, unknown)
        val (report, requests) = documentFontReport(usage(observations).copy(truncated = true), "one", "Owned document")
        val (reordered, _) = documentFontReport(usage(observations.reversed()), "two", "Owned document")
        assertEquals(2, report.missingFaces.size)
        assertEquals(report.missingFaces.map { it.id }, reordered.missingFaces.map { it.id })
        assertEquals(2, requests.size)
        val row = report.missingFaces.single { requests[it.id]?.weight == 400 }
        assertEquals(DocumentFontMatch.SUBSTITUTE, row.match)
        assertEquals("Reported matches: 1 exact · 2 substitute · 1 unknown", row.currentMatchSummary())
        assertEquals(listOf("Exact match: Calibri · Regular", "Substitute: Carlito · Regular",
            "Substitute: Noto Sans · Book", "Unknown match: Other · Medium"), row.mixedResolutions.map { it.description() })
        assertEquals(row, reordered.missingFaces.single { it.id == row.id })
        assertEquals("Substitute: Carlito · Bold", report.missingFaces.single { it.id != row.id }.currentMatchSummary())
        assertEquals("Fonts reported for page 3. Other pages may use additional fonts. Partial report.", report.reportSummary)
        assertEquals("Fonts reported for page 3. Other pages may use additional fonts.", reordered.reportSummary)
        assertTrue(requireNotNull(report.detail).contains("font list is incomplete"))
        assertFalse(requireNotNull(reordered.detail).contains("font list is incomplete"))
        assertEquals("Page 3 · font report · partial report", report.compactDetail)
        assertEquals("Page 3 · font report", reordered.compactDetail)
        val (normalized, _) = documentFontReport(usage(listOf(regular.copy(requestedFamily = " calibri "))), "three", "Owned document")
        assertEquals(row.id, normalized.missingFaces.single().id)
    }

    @Test fun authoredSlideTerminologyPreservesActualObservedIndexAndFaceEvidence() {
        val observed = usage(listOf(face("Calibri", resolved = "Carlito",
            familyMatch = DocumentFontFamilyMatch.SUBSTITUTE))).copy(page = 4, truncated = true)
        val (pages, pageRequests) = documentFontReport(observed, "snapshot", "Owned deck")
        val (slides, slideRequests) = documentFontReport(observed, "snapshot", "Owned deck", authoredSlides = true)
        assertEquals("Fonts reported for slide 5. Other slides may use additional fonts. Partial report.", slides.reportSummary)
        assertEquals("Slide 5 · font report · partial report", slides.compactDetail)
        assertEquals("Some individual characters or symbols may use fonts that are not listed here. This slide's font list is incomplete.", slides.detail)
        assertEquals(pages.missingFaces, slides.missingFaces)
        assertEquals(pageRequests, slideRequests)
        assertEquals(pages.snapshotId, slides.snapshotId)
        assertEquals(pages.status, slides.status)
        assertEquals("Page 5 · font report · partial report", pages.compactDetail)
        val (complete, _) = documentFontReport(observed.copy(truncated = false), "snapshot", "Owned deck", authoredSlides = true)
        assertEquals("Fonts reported for slide 5. Other slides may use additional fonts.", complete.reportSummary)
        assertEquals("Slide 5 · font report", complete.compactDetail)
        assertEquals("Some individual characters or symbols may use fonts that are not listed here.", complete.detail)

        val (fallback, fallbackRequests) = documentFontReport(observed, "fallback", "Owned deck",
            authoredSlides = true, preferredPage = 0)
        assertEquals("Available font report: slide 5. A font report for slide 1 is not available. Other slides may use additional fonts. Partial report.", fallback.reportSummary)
        assertEquals("Observed slide 5 · font report · partial report", fallback.compactDetail)
        assertEquals(slides.missingFaces, fallback.missingFaces)
        assertEquals(slideRequests, fallbackRequests)
        assertEquals(slides.detail, fallback.detail)
        val (fallbackPage, _) = documentFontReport(observed, "fallback-page", "Owned document", preferredPage = 0)
        assertEquals("Available font report: page 5. A font report for page 1 is not available. Other pages may use additional fonts. Partial report.", fallbackPage.reportSummary)
        assertEquals("Observed page 5 · font report · partial report", fallbackPage.compactDetail)
        val (exactPage, _) = documentFontReport(observed, "exact", "Owned deck", authoredSlides = true, preferredPage = 4)
        assertEquals(slides.reportSummary, exactPage.reportSummary)
        assertEquals(slides.compactDetail, exactPage.compactDetail)
    }

    @Test fun layoutDetailsUseActualReportPageAndKeepCollectionAndSynthesisDistinct() {
        val layout = face("Aptos", resolved = "Roboto", synthesizedBold = null)
        val observed = usage(listOf(layout, layout.copy(requestedFamily = "Calibri"),
            layout.copy(collectionIndex = 4, hasFvar = true), layout.copy(synthesizedBold = true, hasFvar = false)) +
            (5..11).map { layout.copy(collectionIndex = it) })
        val (report, _) = documentFontReport(observed, "snapshot", "Owned document", preferredPage = 0)
        val details = report.layoutMatchDetails
        assertEquals(7, details.size)
        assertTrue(details[0].startsWith("Layout match · Roboto · Regular"))
        assertTrue(details[0].contains("SHA-256 ${layout.sha256}"))
        assertTrue(details[0].contains("Synthetic bold unknown · Synthetic italic no"))
        assertTrue(details[0].contains("Variation table (fvar) · Unknown"))
        assertTrue(details[1].contains("Variation table (fvar) · Present"))
        assertTrue(details[2].contains("Variation table (fvar) · Absent"))
        assertTrue(details[1].contains("Face index 4"))
        assertTrue(details[2].contains("Synthetic bold yes"))
        assertTrue(details.last().contains("omitted"))
        assertEquals("Available font report: page 3. A font report for page 1 is not available. Other pages may use additional fonts.", report.reportSummary)
    }

    private fun usage(observations: List<DocumentFontObservation>) = DocumentFontUsage(
        "a".repeat(64), 2, DocumentFontUsageScope.CURRENT_LAYOUT_PRIMARY_FACES, observations, false)

    private fun face(requested: String, weight: Int = 400, italic: Boolean = false,
        resolved: String = requested, resolvedStyle: String = "Regular", resolvedWeight: Int = weight,
        resolvedItalic: Boolean = italic, synthesizedBold: Boolean? = false, synthesizedItalic: Boolean? = false,
        familyMatch: DocumentFontFamilyMatch = DocumentFontFamilyMatch.UNKNOWN,
        faceMatch: DocumentFontFaceMatch = DocumentFontFaceMatch.UNKNOWN) =
        DocumentFontObservation(requested, weight, italic, resolved, resolvedStyle, resolvedWeight,
            resolvedItalic, "b".repeat(64), 0, synthesizedBold, synthesizedItalic,
            familyMatch = familyMatch, faceMatch = faceMatch)
}
