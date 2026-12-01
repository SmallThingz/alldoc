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

    @Test fun initialAuthoredAppearanceRejectsAutomaticPositiveBaseAtRequestedRoughness() {
        val authored = source(false)
        assertTrue(authored.keepsAuthoredAppearance(source(true), paper, ink, 40, 40))
        assertTrue(authored.keepsAuthoredAppearance(source(true), paper, ink, 0, 0))
        assertFalse("Effective fallback roughness0 cannot replace requested40 provenance",
            authored.keepsAuthoredAppearance(source(true), paper, ink, 0, 40))
    }

    @Test fun anotherAuthoredRasterRemainsPublishableWithoutNegativeCaching() {
        assertFalse(source(false).keepsAuthoredAppearance(source(false), paper, ink, 40, 40))
    }

    @Test fun authoredContinuityCannotBorrowAnotherPageOrOwner() {
        assertFalse(source(false).keepsAuthoredAppearance(source(true, page = 1), paper, ink, 40, 40))
        assertFalse(source(false).keepsAuthoredAppearance(source(true, sourceOwner = Any()), paper, ink, 40, 40))
    }

    @Test fun mutableAuthoredFallbackDoesNotAcquireImmutableContinuity() {
        assertFalse(source(false, immutable = false).keepsAuthoredAppearance(source(true), paper, ink, 40, 40))
    }

    @Test fun requestedAppearanceChangeAllowsAuthoredRecovery() {
        val authored = source(false)
        assertFalse(authored.keepsAuthoredAppearance(source(true), paper + 1, ink, 40, 40))
        assertFalse(authored.keepsAuthoredAppearance(source(true), paper, ink - 1, 40, 40))
        assertFalse(authored.keepsAuthoredAppearance(source(true), paper, ink, 80, 40))
    }

    @Test fun authoredPaletteAlphaDoesNotInventAnAppearanceChange() {
        assertTrue(source(false).keepsAuthoredAppearance(source(true), paper or (0xff shl 24),
            ink or (0xff shl 24), 40, 40))
    }

    @Test fun authoredGuardDoesNotReplaceThePositiveFailureGuard() {
        val positive = source(true)
        assertFalse(positive.keepsAuthoredAppearance(source(false), paper, ink, 40, 40))
        assertTrue(positive.keepsAppliedAppearance(source(false), paper, ink, 40))
    }
}
