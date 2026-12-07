package app.smallthingz.alldoc.engine

import java.io.Closeable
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

    @Test fun emptyHolderPublishesOnlyAfterCopyAndSourceCloseAndCannotReopen() = fixture { directory ->
        val holder = OwnedPdfReaderInput.empty()
        val source = File(directory, "source").apply { writeText("original") }
        val snapshot = File(directory, "snapshot")
        val stream = source.inputStream()
        var closes = 0
        assertFalse(holder.isReady)
        holder.admitSnapshot(Closeable {
            assertFalse(holder.isReady)
            assertTrue(snapshot.isFile)
            closes++
            stream.close()
        }, { snapshot.apply { assertTrue(createNewFile()) } }, { path, prefix ->
            assertSame(snapshot, path)
            assertFalse(holder.isReady)
            writePdfHeader(path, prefix)
        })
        assertTrue(holder.isReady)
        assertEquals(1, closes)
        assertEquals("%PDF-test", snapshot.readText())
        assertThrows(IllegalStateException::class.java) {
            holder.admitSnapshot(Closeable { fail("a rejected new source was consumed") },
                { error("reopened") }, { _, _ -> error("copied twice") })
        }
        holder.close(); holder.close()
        assertFalse(holder.isReady)
        assertFalse(snapshot.exists())
        assertEquals("original", source.readText())
    }

    @Test fun rejectedAdmissionDoesNotAcknowledgeOrCloseTheCallersSource() = fixture { directory ->
        val holder = OwnedPdfReaderInput.empty()
        holder.close()
        val stream = File(directory, "rejected").apply { writeText("source") }.inputStream()
        var closes = 0
        var incoming: Closeable? = Closeable { closes++; stream.close() }
        val source = checkNotNull(incoming)
        try {
            assertThrows(IllegalStateException::class.java) {
                holder.admitSnapshot(source, { error("allocated a snapshot") }, { _, _ -> error("copied") },
                    checkCurrent = { fail("checked a rejected source") }, onAdopt = { incoming = null })
            }
            holder.close()
            assertSame(source, incoming)
            assertEquals(0, closes)
            assertEquals('s'.code, stream.read())
        } finally {
            source.close()
        }
        assertEquals(1, closes)
    }

    @Test fun failureAfterAdoptionLeavesOnlyTheInnerOwnerWithRetryableSource() = fixture { directory ->
        val holder = OwnedPdfReaderInput.empty()
        val stream = File(directory, "adopted").apply { writeText("source") }.inputStream()
        val cancelled = IOException("cancelled at the first check")
        val closeFailed = IOException("source close failed")
        var closes = 0
        var acks = 0
        var incoming: Closeable? = Closeable {
            if (++closes == 1) throw closeFailed
            stream.close()
        }
        val source = checkNotNull(incoming)
        try {
            val failure = assertThrows(IOException::class.java) {
                holder.admitSnapshot(source, { error("allocated after cancellation") }, { _, _ -> error("copied") },
                    checkCurrent = {
                        assertNull(incoming)
                        assertEquals(1, acks)
                        assertFalse(holder.isReady)
                        throw cancelled
                    }, onAdopt = { incoming = null; acks++ })
            }
            assertSame(cancelled, failure)
            assertSame(closeFailed, failure.suppressed.single())
            assertNull(incoming)
            assertEquals(1, closes)
            holder.close(); holder.close()
            assertEquals(2, closes)
            assertEquals(1, acks)
        } finally {
            stream.close()
        }
    }

    @Test fun failedCopyOrHeaderLeavesAnUnreadableSnapshotForExplicitClose() = fixture { directory ->
        for (copyThrows in listOf(false, true)) {
            val holder = OwnedPdfReaderInput.empty()
            val snapshot = File(directory, "snapshot-$copyThrows")
            var sourceClosed = false
            val failure = assertThrows(IOException::class.java) {
                holder.admitSnapshot(Closeable { sourceClosed = true },
                    { snapshot.apply { assertTrue(createNewFile()) } }, { path, prefix ->
                        assertFalse(holder.isReady)
                        path.writeText("not PDF")
                        if (copyThrows) throw IOException("copy failed")
                        "not P".toByteArray().copyInto(prefix)
                        path.length()
                    })
            }
            assertEquals(if (copyThrows) "copy failed" else "The admitted input is not a PDF", failure.message)
            assertTrue(sourceClosed)
            assertFalse(holder.isReady)
            assertEquals("not PDF", snapshot.readText())
            holder.close(); holder.close()
            assertFalse(snapshot.exists())
        }
    }

    @Test fun failedSourceCloseKeepsBothOwnersForExplicitRetry() = fixture { directory ->
        val holder = OwnedPdfReaderInput.empty()
        val original = File(directory, "original").apply { writeText("source") }
        val stream = original.inputStream()
        val snapshot = File(directory, "snapshot")
        var attempts = 0
        val failure = assertThrows(IOException::class.java) {
            holder.admitSnapshot(Closeable {
                if (++attempts <= 2) throw IOException("source close failed")
                stream.close()
            }, { snapshot.apply { assertTrue(createNewFile()) } }, ::writePdfHeader)
        }
        assertEquals("source close failed", failure.message)
        assertFalse(holder.isReady)
        assertTrue(snapshot.exists())
        assertThrows(IOException::class.java) { holder.close() }
        assertTrue(snapshot.exists())
        holder.close(); holder.close()
        assertEquals(3, attempts)
        assertFalse(snapshot.exists())
        assertEquals("source", original.readText())
    }

    @Test fun failedAdmissionUnlinkKeepsRetryWithoutDecrementingAgain() = fixture { directory ->
        val holder = OwnedPdfReaderInput.empty()
        // Deterministic final unlink fault; this directory is never accepted as input.
        val snapshot = File(directory, "blocked").apply { assertTrue(mkdir()) }
        val child = File(snapshot, "child").apply { writeText("keep") }
        assertThrows(IOException::class.java) {
            holder.admitSnapshot(Closeable {}, { snapshot }, { _, _ -> throw IOException("copy failed") })
        }
        assertFalse(holder.isReady)
        assertThrows(IOException::class.java) { holder.close() }
        assertTrue(child.exists())
        assertTrue(child.delete())
        holder.close(); holder.close()
        assertFalse(snapshot.exists())
    }

    @Test fun closeDuringCopyRetiresAdmissionWithoutDeletingItsOpenDestination() = fixture { directory ->
        val holder = OwnedPdfReaderInput.empty()
        val snapshot = File(directory, "snapshot")
        val failure = assertThrows(IOException::class.java) {
            holder.admitSnapshot(Closeable {}, { snapshot.apply { assertTrue(createNewFile()) } },
                { path, prefix ->
                    assertThrows(IOException::class.java) { holder.close() }
                    assertTrue(path.exists())
                    writePdfHeader(path, prefix)
                })
        }
        assertEquals("PDF input retired during admission", failure.message)
        assertFalse(holder.isReady)
        assertEquals("%PDF-test", snapshot.readText())
        holder.close()
        assertFalse(snapshot.exists())
    }

    @Test fun lateDescriptorDebtDoesNotReplaceTheActiveInputOrGetRetriedByAnotherCall() = fixture { directory ->
        val snapshot = File(directory, "snapshot").apply { writeText("source") }
        val original = OwnedDocumentInput(snapshot)
        val lease = OwnedPdfReaderInput.retain(original)
        val output = File(directory, "result").apply { writeText("result") }.inputStream()
        val lost = IOException("late result close failed")
        val cancelled = IOException("candidate cancelled")
        var attempts = 0
        val descriptor = Closeable {
            if (++attempts <= 2) throw lost
            output.close()
        }
        var checks = 0
        val failure = assertThrows(IOException::class.java) {
            lease.withDescriptor({ if (++checks == 2) throw cancelled }) {
                assertSame(original, it)
                descriptor
            }
        }
        assertSame(cancelled, failure)
        assertSame(lost, failure.suppressed.single())
        assertEquals(1, attempts)
        assertTrue(lease.hasPendingDescriptorClose)
        assertTrue(lease.isReady)
        assertThrows(IllegalStateException::class.java) {
            lease.withDescriptor<Closeable>({ fail("checked a blocked call") }) { error("opened a second result") }
        }
        assertEquals(1, attempts)
        assertSame(lost, assertThrows(IOException::class.java) { lease.close() })
        assertTrue(lease.hasPendingDescriptorClose)
        assertEquals("source", snapshot.readText())
        original.release()
        // Close tried the input owner independently even though the late
        // descriptor's explicit retry failed.
        assertFalse(snapshot.exists())
        lease.close(); lease.close()
        assertEquals(3, attempts)
        assertFalse(lease.hasPendingDescriptorClose)
    }

    @Test fun failedDescriptorAndUnlinkStayIndependentlyRetryableInOneClose() = fixture { directory ->
        val blocked = File(directory, "blocked").apply { assertTrue(mkdir()) }
        val child = File(blocked, "child").apply { writeText("keep") }
        val original = OwnedDocumentInput(blocked)
        val lease = OwnedPdfReaderInput.retain(original)
        original.release()
        val output = File(directory, "result").apply { writeText("result") }.inputStream()
        val descriptorError = IOException("late descriptor")
        var attempts = 0
        var checks = 0
        assertThrows(IOException::class.java) {
            lease.withDescriptor({ if (++checks == 2) throw IOException("refused") }) {
                Closeable {
                    if (++attempts <= 2) throw descriptorError
                    output.close()
                }
            }
        }
        val failed = assertThrows(IOException::class.java) { lease.close() }
        assertSame(descriptorError, failed)
        assertEquals("Could not release document input", failed.suppressed.single().message)
        assertTrue(lease.hasPendingDescriptorClose)
        assertTrue(child.delete())
        lease.close(); lease.close()
        assertEquals(3, attempts)
        assertFalse(lease.hasPendingDescriptorClose)
        assertFalse(blocked.exists())
    }

    private fun writePdfHeader(path: File, prefix: ByteArray): Long {
        val bytes = "%PDF-test".toByteArray()
        path.writeBytes(bytes)
        bytes.copyInto(prefix, endIndex = prefix.size)
        return bytes.size.toLong()
    }

    private fun fixture(test: (File) -> Unit) {
        val directory = Files.createTempDirectory("alldoc-owned-pdf-").toFile()
        try { test(directory) } finally { directory.deleteRecursively() }
    }
}
