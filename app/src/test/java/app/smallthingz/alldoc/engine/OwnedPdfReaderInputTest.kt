package app.smallthingz.alldoc.engine

import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

/** Actual owner/lease cleanup on the host filesystem; no Android descriptor or renderer is simulated. */
class OwnedPdfReaderInputTest {
    @Test fun retainedLeasesDeleteOnlyAfterLastOwnerAndCloseIsIdempotent() = fixture { directory ->
        val file = File(directory, "snapshot").apply { writeText("owned source bytes") }
        val original = OwnedDocumentInput(file)
        val first = OwnedPdfReaderInput.retain(original)
        val second = OwnedPdfReaderInput.retain(original)
        original.release()
        first.close(); first.close()
        assertEquals("owned source bytes", file.readText())
        second.close(); second.close()
        assertFalse(file.exists())
    }

    @Test fun failedUnlinkStaysRetryableWithoutReleasingTwice() = fixture { directory ->
        val blocked = File(directory, "blocked").apply { mkdir() }
        val child = File(blocked, "child").apply { writeText("keep") }
        val original = OwnedDocumentInput(blocked)
        val lease = OwnedPdfReaderInput.retain(original)
        original.release()
        assertThrows(IOException::class.java) { lease.close() }
        assertThrows(IOException::class.java) { lease.close() }
        assertTrue(child.exists())
        assertTrue(child.delete())
        lease.close(); lease.close()
        assertFalse(blocked.exists())
    }

    @Test fun deletionRetryCannotReleaseAnActiveOwner() = fixture { directory ->
        val file = File(directory, "snapshot").apply { writeText("keep") }
        val original = OwnedDocumentInput(file)
        assertThrows(IllegalStateException::class.java) { original.retryDelete() }
        assertEquals("keep", file.readText())
        original.release()
        assertFalse(file.exists())
    }

    private fun fixture(test: (File) -> Unit) {
        val directory = Files.createTempDirectory("alldoc-owned-pdf-").toFile()
        try { test(directory) } finally { directory.deleteRecursively() }
    }
}
