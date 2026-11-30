package app.smallthingz.alldoc.ui

import org.junit.Assert.*
import org.junit.Test

class NativeReaderEditStatusTest {
    @Test fun statusUsesFirstMeaningfulLineWithoutStackOrBlankPrefix() {
        assertNull(nativeEditorFailureStatus(null))
        assertNull(nativeEditorFailureStatus(" \t\r\n\n"))
        assertEquals("Preview unavailable; your source is preserved.", nativeEditorFailureStatus(
            " \r\n\t\n  Preview unavailable; your source is preserved.  \r\n" +
                "java.io.IOException: detailed cause\n    at renderer.Frame.run(Frame.kt:42)"))
        assertEquals("Failure after blank lines", nativeEditorFailureStatus(
            "\n".repeat(10_000) + "Failure after blank lines\nstack"))
    }

    @Test fun statusClipsOnlyOverlongFirstLinesAndKeepsSupplementaryScalarsWhole() {
        val exact = "x".repeat(160)
        assertEquals(exact, nativeEditorFailureStatus(exact))
        assertEquals(exact, nativeEditorFailureStatus(exact + "\nstack"))
        assertEquals("x".repeat(159) + "…", nativeEditorFailureStatus("x".repeat(100_000) + "\nstack"))
        assertEquals("Already concise…", nativeEditorFailureStatus("Already concise…"))
        val emoji = "\uD83D\uDE00"
        assertEquals("x".repeat(158) + "…", nativeEditorFailureStatus("x".repeat(158) + emoji + "tail"))
        assertEquals("x".repeat(157) + emoji + "…", nativeEditorFailureStatus("x".repeat(157) + emoji + "tail"))
        assertEquals("x".repeat(158) + emoji, nativeEditorFailureStatus("x".repeat(158) + emoji))
    }
}
