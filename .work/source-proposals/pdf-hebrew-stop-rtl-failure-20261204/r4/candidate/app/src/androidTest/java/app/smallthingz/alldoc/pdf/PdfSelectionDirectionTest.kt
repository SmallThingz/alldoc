package app.smallthingz.alldoc.pdf

import android.os.CancellationSignal
import android.os.OperationCanceledException
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.PageTextScope
import app.smallthingz.alldoc.engine.PageTextSelection
import app.smallthingz.alldoc.engine.TextBoundary
import app.smallthingz.alldoc.engine.TextBox
import org.junit.Assert.*
import org.junit.Test

class PdfSelectionDirectionTest {
    private fun selection(text: String = "אב") = PageTextSelection(text,
        if (text.isEmpty()) emptyList() else listOf(TextBox(0, text.length, .46f, .28f, .52f, .30f)),
        TextBoundary(-1, .52f, .30f, platformIsRtl = false),
        TextBoundary(-1, .46f, .30f, platformIsRtl = false), canSelectAll = false)

    private fun metadata(text: String = "אב\nExcluded", complete: Boolean = true) =
        PageText(text, emptyList(), complete = complete, scope = PageTextScope.WHOLE_PAGE)

    @Test fun droppedFalseBitsRecoverWithoutChangingAnyNativePayload() {
        for (text in listOf("אב", "א\u05b0ב", "مرحبا")) {
            val raw = selection(text)
            var reads = 0
            val fixed = pdfSelectionDirection(raw, true, 600, 2400, CancellationSignal()) { reads++; metadata(text) }
            assertEquals(1, reads)
            assertTrue(fixed.start.isRtl && fixed.end.isRtl)
            assertEquals(false, fixed.start.platformIsRtl)
            assertEquals(false, fixed.end.platformIsRtl)
            assertSame(raw.text, fixed.text)
            assertSame(raw.boxes, fixed.boxes)
            assertEquals(raw.start, fixed.start.copy(isRtl = raw.start.isRtl))
            assertEquals(raw.end, fixed.end.copy(isRtl = raw.end.isRtl))
            assertEquals(raw.canSelectAll, fixed.canSelectAll)
        }
    }

    @Test fun mixedNeutralDigitsControlsAndUnresolvedGeometryKeepRawDirections() {
        val raws = listOf("", "abc", "אב a", "אב1", "אב١", "אב ", "אב\n", "!", "\u0301אב", "\u202dאב\u202c",
            "\u061cאב", "אב\u061c", "\u200fאב", "אב\u200f")
            .map(::selection) + listOf(
                selection().let { it.copy(start = it.start.copy(x = .46f), end = it.end.copy(x = .52f)) },
                selection().let { it.copy(end = it.end.copy(y = .5f)) },
                selection().let { it.copy(start = it.start.copy(x = .9f)) },
                selection().copy(boxes = listOf(TextBox(0, 2, .46f, .28f, .52f, .29f),
                    TextBox(0, 2, .46f, .31f, .52f, .32f))),
                selection().copy(boxes = listOf(TextBox(0, 1, .46f, .28f, .52f, .30f))),
            )
        for (raw in raws) {
            val same = pdfSelectionDirection(raw, true, 600, 2400, CancellationSignal()) {
                fail("Ambiguous native selection must not read page metadata"); metadata()
            }
            assertSame(raw, same)
        }
        val raw = selection()
        assertSame(raw, pdfSelectionDirection(raw, false, 600, 2400, CancellationSignal()) {
            fail("Index-only selection must stay unchanged"); metadata()
        })
    }

    @Test fun externalBidiControlsOrIncompleteMetadataPreventSelectedWordGuessing() {
        val raw = selection()
        for (control in listOf('\u061c', '\u200e', '\u200f', '\u202a', '\u202b', '\u202c',
            '\u202d', '\u202e', '\u2066', '\u2067', '\u2068', '\u2069')) {
            assertSame(raw, pdfSelectionDirection(raw, true, 600, 2400, CancellationSignal()) {
                metadata("$control prefix אב")
            })
        }
        for (page in listOf(metadata("", false), metadata("אב", false), metadata(""),
            PageText("אב", emptyList()))) {
            assertSame(raw, pdfSelectionDirection(raw, true, 600, 2400, CancellationSignal()) { page })
        }
    }

    @Test fun unavailableOptionalMetadataKeepsNativeSelectionWithoutSwallowingCancellation() {
        val raw = selection()
        for (failure in listOf(java.io.IOException("Metadata unavailable"), IllegalStateException("Page closed"))) {
            assertSame(raw, pdfSelectionDirection(raw, true, 600, 2400, CancellationSignal()) { throw failure })
            val signal = CancellationSignal()
            assertThrows(OperationCanceledException::class.java) {
                pdfSelectionDirection(raw, true, 600, 2400, signal) { signal.cancel(); throw failure }
            }
        }
        val cancelled = java.util.concurrent.CancellationException("Supplier cancelled before signal propagation")
        assertSame(cancelled, assertThrows(java.util.concurrent.CancellationException::class.java) {
            pdfSelectionDirection(raw, true, 600, 2400, CancellationSignal()) { throw cancelled }
        })
        val platformCancelled = OperationCanceledException()
        assertSame(platformCancelled, assertThrows(OperationCanceledException::class.java) {
            pdfSelectionDirection(raw, true, 600, 2400, CancellationSignal()) { throw platformCancelled }
        })
        assertThrows(IllegalArgumentException::class.java) {
            pdfSelectionDirection(raw, true, 600, 2400, CancellationSignal()) {
                throw IllegalArgumentException("Unexpected supplier contract failure")
            }
        }
    }

    @Test fun trustedTrueAndCancellationRemainAuthoritative() {
        val raw = selection("Latin").let { it.copy(
            start = it.start.copy(isRtl = true, platformIsRtl = true),
            end = it.end.copy(isRtl = true, platformIsRtl = true)) }
        assertSame(raw, pdfSelectionDirection(raw, true, 600, 2400, CancellationSignal()) {
            fail("Native true direction must remain authoritative"); metadata()
        })
        val partial = selection().let { it.copy(start = it.start.copy(isRtl = true, platformIsRtl = true)) }
        val fixed = pdfSelectionDirection(partial, true, 600, 2400, CancellationSignal()) { metadata() }
        assertTrue(fixed.start.isRtl && fixed.end.isRtl)
        assertEquals(true, fixed.start.platformIsRtl)
        assertEquals(false, fixed.end.platformIsRtl)
        assertThrows(OperationCanceledException::class.java) {
            pdfSelectionDirection(selection(), true, 600, 2400, CancellationSignal().apply { cancel() }) { metadata() }
        }
        val signal = CancellationSignal()
        assertThrows(OperationCanceledException::class.java) {
            pdfSelectionDirection(selection(), true, 600, 2400, signal) { signal.cancel(); metadata() }
        }
    }
}
