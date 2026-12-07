package app.smallthingz.alldoc.engine

import app.smallthingz.alldoc.pdf.OwnedPdfExportCleanup
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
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

    @Test fun failedOwnedLinkUnlinkRetainsSnapshotAndRetriesOnlyTheExactRequest() = fixture { cache ->
        val snapshot = File(cache, "source").apply { writeText("A") }
        val other = File(cache, "other").apply { mkdir() }
        val untouched = File(other, "input.pdf").apply { writeText("B") }
        val owner = OwnedDocumentInput(snapshot)
        val lease = OwnedPdfReaderInput.retain(owner)
        owner.release()
        val seen = mutableListOf<Path>()
        val denied = IOException("owned link unlink failed")
        var remainingFailures = 2
        val cleanup = OwnedPdfExportCleanup { path ->
            seen.add(path)
            if (path.fileName.toString() == "input.pdf" && remainingFailures-- > 0) throw denied
            Files.deleteIfExists(path)
        }
        lateinit var directory: File
        val failure = assertThrows(IOException::class.java) {
            lease.withOwnedExport<Closeable>({}, cleanup) { held, request ->
                assertSame(owner, held)
                directory = request.createDirectory(cache.toPath())
                Files.createLink(directory.toPath().resolve("input.pdf"), snapshot.toPath())
                File(directory, "result.json").writeText("{}")
                request.finishProducer()
                error("returned an unsettled export")
            }
        }
        val link = directory.toPath().resolve("input.pdf")
        assertSame(denied, failure)
        assertTrue(Files.isSameFile(link, snapshot.toPath()))
        assertFalse(File(directory, "result.json").exists()) // Sibling cleanup was attempted.
        assertTrue(lease.hasPendingExportCleanup)
        assertThrows(IllegalStateException::class.java) {
            lease.withOwnedExport<Closeable>({ fail("checked a lease in cleanup debt") }) { _, _ -> error("ran") }
        }
        assertEquals(1, seen.count { it == link }) // No silent retry in lease exit or later work.
        assertSame(denied, assertThrows(IOException::class.java) { lease.close() })
        assertTrue(snapshot.exists())
        assertTrue(Files.isSameFile(link, snapshot.toPath()))
        assertTrue(lease.hasPendingExportCleanup)
        lease.close(); lease.close()
        assertFalse(lease.hasPendingExportCleanup)
        assertFalse(directory.exists())
        assertFalse(snapshot.exists())
        assertEquals(3, seen.count { it == link })
        assertEquals(1, seen.count { it.fileName.toString() == "result.json" })
        assertEquals("B", untouched.readText())
        assertTrue(seen.all { it == directory.toPath() || it.parent == directory.toPath() })
    }

    @Test fun lateCancelledRequestCannotReadOrCloseSuccessorExport() = fixture { cache ->
        val sourceA = File(cache, "source-A").apply { writeText("A") }
        val sourceB = File(cache, "source-B").apply { writeText("B") }
        val ownerA = OwnedDocumentInput(sourceA)
        val ownerB = OwnedDocumentInput(sourceB)
        val a = OwnedPdfReaderInput.retain(ownerA)
        val b = OwnedPdfReaderInput.retain(ownerB)
        ownerA.release(); ownerB.release()
        val cancelled = IOException("cancelled after producer handoff")
        var aClosed = 0
        var bClosed = 0
        var checks = 0

        val accepted = b.withOwnedExport({}) { heldB, requestB ->
            assertSame(ownerB, heldB)
            val dirB = requestB.createDirectory(cache.toPath())
            val linkB = Files.createLink(dirB.toPath().resolve("input.pdf"), sourceB.toPath())
            val outputB = File(dirB, "reader-page.pdf").apply { writeText("B") }.inputStream()
            val candidateB = Closeable { bClosed++; outputB.close() }
            requestB.ownCandidate(candidateB)
            try {
                assertSame(cancelled, assertThrows(IOException::class.java) {
                    a.withOwnedExport({ if (++checks == 2) throw cancelled }) { heldA, requestA ->
                        assertSame(ownerA, heldA)
                        val dirA = requestA.createDirectory(cache.toPath())
                        Files.createLink(dirA.toPath().resolve("input.pdf"), sourceA.toPath())
                        val outputA = File(dirA, "reader-page.pdf").apply { writeText("A") }.inputStream()
                        val candidateA = Closeable { aClosed++; outputA.close() }
                        requestA.ownCandidate(candidateA)
                        requestA.finishProducer()
                        requestA.handoffCandidate()
                        assertFalse(dirA.exists())
                        candidateA
                    }
                })
                a.close(); a.close()
                assertEquals(1, aClosed)
                assertFalse(sourceA.exists())
                assertTrue(Files.isSameFile(linkB, sourceB.toPath()))
                assertEquals(0, bClosed)
                assertEquals('B'.code, outputB.read())
                requestB.finishProducer()
                requestB.handoffCandidate()
                candidateB
            } catch (failure: Throwable) {
                requestB.close()
                throw failure
            }
        }
        checkNotNull(accepted).close()
        b.close(); b.close()
        assertEquals(1, bClosed)
        assertFalse(sourceB.exists())
    }

    @Test fun replacedExportPathDoesNotGrantCleanupAuthorityOverAnotherDirectory() = fixture { cache ->
        val cleanup = OwnedPdfExportCleanup()
        val directory = cleanup.createDirectory(cache.toPath()).toPath()
        val original = cache.toPath().resolve("saved")
        Files.move(directory, original)
        val other = Files.createDirectory(cache.toPath().resolve("other"))
        val otherInput = other.resolve("input.pdf").toFile().apply { writeText("other") }
        Files.createSymbolicLink(directory, other)
        assertThrows(IOException::class.java) { cleanup.finishProducer() }
        assertTrue(cleanup.pending)
        assertEquals("other", otherInput.readText())
        Files.delete(directory)
        Files.move(original, directory)
        cleanup.close()
        assertFalse(cleanup.pending)
        assertEquals("other", otherInput.readText())
    }

    @Test fun missingExportPathRetainsDebtUntilExactDirectoryReturns() = fixture { cache ->
        val cleanup = OwnedPdfExportCleanup()
        val dir = cleanup.createDirectory(cache.toPath()).toPath()
        val snapshot = File(cache, "snapshot").apply { writeText("original") }.toPath()
        Files.createLink(dir.resolve("input.pdf"), snapshot)
        val moved = cache.toPath().resolve("renamed-request")
        Files.move(dir, moved)

        assertThrows(IOException::class.java) { cleanup.finishProducer() }
        assertTrue(cleanup.pending)
        assertTrue(Files.isSameFile(moved.resolve("input.pdf"), snapshot))
        assertThrows(IOException::class.java) { cleanup.close() }
        assertTrue(cleanup.pending)

        Files.move(moved, dir)
        cleanup.close(); cleanup.close()
        assertFalse(cleanup.pending)
        assertFalse(Files.exists(dir))
        assertTrue(Files.exists(snapshot))
    }

    @Test fun absentFinalUnlinkDoesNotConfirmThisOwnerRemovedTheDirectory() = fixture { cache ->
        lateinit var directory: Path
        val moved = cache.toPath().resolve("disappeared-before-unlink")
        var renameOnUnlink = true
        val cleanup = OwnedPdfExportCleanup { path ->
            if (path == directory && renameOnUnlink) {
                renameOnUnlink = false
                Files.move(path, moved)
            }
            Files.deleteIfExists(path)
        }
        directory = cleanup.createDirectory(cache.toPath()).toPath()
        assertThrows(IOException::class.java) { cleanup.finishProducer() }
        assertTrue(cleanup.pending)
        assertTrue(Files.isDirectory(moved))
        Files.move(moved, directory)
        cleanup.close()
        assertFalse(cleanup.pending)
    }

    @Test fun unprovenInitialDirectoryIdentityNeverBecomesCleanupAuthority() = fixture { cache ->
        for (throwsOnRead in listOf(false, true)) {
            var lookups = 0
            var unlinks = 0
            lateinit var directory: Path
            val cleanup = OwnedPdfExportCleanup(attributes = { path ->
                directory = path
                val actual = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                if (++lookups != 1) actual
                else if (throwsOnRead) throw IOException("initial attributes failed")
                else object : BasicFileAttributes by actual { override fun fileKey(): Any? = null }
            }, unlink = { path -> unlinks++; Files.deleteIfExists(path) })

            assertThrows(IOException::class.java) { cleanup.createDirectory(cache.toPath()) }
            assertTrue(cleanup.pending)
            val protected = directory.resolve("input.pdf").toFile().apply { writeText("keep") }
            assertThrows(IOException::class.java) { cleanup.close() }
            assertTrue(cleanup.pending)
            assertEquals(1, lookups)
            assertEquals(0, unlinks)
            assertEquals("keep", protected.readText())
        }
    }

    @Test fun permitBlocksSuccessorUntilExactChildExitAndReleasesOnlyOnce() = fixture { cache ->
        for (throwsOnStop in listOf(false, true)) {
            val slot = Semaphore(1, true)
            var failUnlink = true
            val refusedUnlink = IOException("unlink failed after child exit")
            val a = OwnedPdfExportCleanup { path ->
                if (path.fileName.toString() == "input.pdf" && failUnlink) throw refusedUnlink
                Files.deleteIfExists(path)
            }
            val b = OwnedPdfExportCleanup()
            assertTrue(a.tryAcquireSlot(slot))
            val dir = a.createDirectory(cache.toPath()).toPath()
            dir.resolve("input.pdf").toFile().writeText("keep")
            var running = true
            val process = object : Process() {
                override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()
                override fun getInputStream(): InputStream = InputStream.nullInputStream()
                override fun getErrorStream(): InputStream = InputStream.nullInputStream()
                override fun waitFor(): Int = exitValue()
                override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = !running
                override fun isAlive(): Boolean = running
                override fun exitValue(): Int {
                    if (running) throw IllegalThreadStateException()
                    return 0
                }
                override fun destroy() {
                    if (throwsOnStop && running) throw IOException("child stop failed")
                }
                override fun destroyForcibly(): Process = this
            }
            a.ownChild(process)
            assertThrows(IOException::class.java) { a.finishProducer() }
            assertTrue(a.pending)
            assertEquals("keep", dir.resolve("input.pdf").toFile().readText())
            assertEquals(0, slot.availablePermits())
            assertFalse(b.tryAcquireSlot(slot))

            running = false
            assertSame(refusedUnlink, assertThrows(IOException::class.java) { a.close() })
            assertTrue(a.pending) // Files are still owed; the confirmed child no longer holds the slot.
            assertTrue(b.tryAcquireSlot(slot))
            failUnlink = false
            a.close(); a.close()
            assertFalse(a.pending)
            assertEquals(0, slot.availablePermits())
            b.close(); b.close()
            assertEquals(1, slot.availablePermits())
        }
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
