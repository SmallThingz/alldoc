package app.smallthingz.alldoc.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfReaderContinuityTest {
    private val owner = Any()
    private val paper = 0x121212
    private val ink = 0xeeeeee
    private fun source(applied: Boolean, immutable: Boolean = true, page: Int = 0,
        sourceOwner: Any = owner) = PdfReaderSource(sourceOwner, page,
        if (applied) Any() else null, paper, ink, if (applied) 40 else 0, immutable)

    @Test fun sameImmutablePolicyRejectsAuthoredFallbackDespiteItsZeroRoughness() {
        assertTrue(source(true).keepsAppliedAppearance(source(false), paper, ink, 40))
    }

    @Test fun freshOrPreviouslyAuthoredPageKeepsWholePageFallback() {
        assertFalse(source(false).keepsAppliedAppearance(source(false), paper, ink, 40))
    }

    @Test fun anotherPositiveBaseRemainsPublishable() {
        assertFalse(source(true).keepsAppliedAppearance(source(true), paper, ink, 40))
    }

    @Test fun mutableDescriptorDoesNotAcquireImmutableContinuity() {
        assertFalse(source(true, immutable = false).keepsAppliedAppearance(source(false), paper, ink, 40))
    }

    @Test fun anotherDocumentOrPageCannotBorrowThePositiveProvenance() {
        assertFalse(source(true).keepsAppliedAppearance(source(false, sourceOwner = Any()), paper, ink, 40))
        assertFalse(source(true).keepsAppliedAppearance(source(false, page = 1), paper, ink, 40))
    }

    @Test fun explicitPaperInkAndRoughnessChangesDoNotPinAnOldAppearance() {
        val positive = source(true)
        assertFalse(positive.keepsAppliedAppearance(source(false), paper + 1, ink, 40))
        assertFalse(positive.keepsAppliedAppearance(source(false), paper, ink - 1, 40))
        assertFalse(positive.keepsAppliedAppearance(source(false), paper, ink, 80))
    }

    @Test fun paletteAlphaDoesNotChangeTheDerivativeRgbKey() {
        assertTrue(source(true).keepsAppliedAppearance(source(false), paper or (0xff shl 24), ink or (0xff shl 24), 40))
    }
}
