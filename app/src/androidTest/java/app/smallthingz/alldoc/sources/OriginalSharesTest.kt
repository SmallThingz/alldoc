package app.smallthingz.alldoc.sources

import android.app.ActivityOptions
import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.ResultReceiver
import android.provider.OpenableColumns
import android.system.Os
import android.util.AtomicFile
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.ui.ReaderPersistenceTest
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class OriginalSharesTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private fun digest(file: File): String = file.inputStream().use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(8192)
        while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
        digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private fun original(prepared: PreparedDocument) = OriginalSnapshot(requireNotNull(prepared.snapshotFile),
        prepared.hash, prepared.sizeBytes, prepared.displayName, requireNotNull(prepared.originalMimeType))
    private fun blob(ticket: OriginalShares.Ticket, hash: String) = File(ticket.recordFile.parentFile!!.parentFile!!.parentFile, "blobs/$hash")
    private fun fixture(block: (ReaderPersistenceTest.ScopedContext) -> Unit) {
        val context = ReaderPersistenceTest.ScopedContext(instrumentation.targetContext)
        try { block(context) } finally { context.clear() }
    }

    @Test fun admittedBytesSurviveChangedSourceSessionCloseReopenAndProviderRecreation() = fixture { context ->
        val file = File(context.root, "Original 名.md").apply { writeText("# Exact original\n\n**${UUID.randomUUID()}**\n") }
        val sources = DocumentSources(context)
        val prepared = sources.open(Uri.fromFile(file), CopySettings(enabled = false), CancellationSignal())
        val snapshot = original(prepared)
        val before = Os.stat(snapshot.file.path)
        val ticket = try {
            file.writeText("The original URI now contains unrelated replacement bytes.")
            OriginalShares.prepare(context, snapshot, CancellationSignal()).also {
                assertEquals(before.st_mtim, Os.stat(snapshot.file.path).st_mtim)
                assertEquals(snapshot.hash, digest(snapshot.file))
            }
        } finally { prepared.close(); sources.close() }
        try {
            OriginalShares.claim(ticket)
            val copied = Os.stat(blob(ticket, snapshot.hash).path)
            assertFalse("Durable sharing owns an independent copy", before.st_dev == copied.st_dev && before.st_ino == copied.st_ino)
            assertEquals(snapshot.bytes, copied.st_size)
            assertEquals(snapshot.hash, digest(blob(ticket, snapshot.hash)))
            assertFalse(snapshot.file.exists())
            // A new provider object reads durable metadata, without the source/session or a remembered result.
            fun resolver() = ContentResolver.wrap(OriginalShareProvider().apply {
                attachInfo(context, android.content.pm.ProviderInfo().apply {
                    authority = context.packageName + ".originals"; exported = false; grantUriPermissions = true
                })
            })
            repeat(2) {
                val resolver = resolver()
                assertEquals("text/markdown", resolver.getType(ticket.uri))
                resolver.query(ticket.uri, null, null, null, null)!!.use {
                    assertTrue(it.moveToFirst())
                    assertEquals(file.name, it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)))
                    assertEquals(snapshot.bytes, it.getLong(it.getColumnIndexOrThrow(OpenableColumns.SIZE)))
                }
                val actual = resolver.openFileDescriptor(ticket.uri, "r")!!.use { descriptor ->
                    ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input -> input.readBytes() }
                }
                assertEquals(snapshot.hash, MessageDigest.getInstance("SHA-256").digest(actual)
                    .joinToString("") { "%02x".format(it.toInt() and 255) })
                assertThrows(java.io.FileNotFoundException::class.java) { resolver.openFileDescriptor(ticket.uri, "rw") }
                assertThrows(java.io.FileNotFoundException::class.java) {
                    resolver.openFileDescriptor(ticket.uri.buildUpon().appendPath("..").build(), "r")
                }
            }
            assertEquals("The original URI now contains unrelated replacement bytes.", file.readText())
        } finally { OriginalShares.finish(ticket, false) }
        assertFalse(blob(ticket, snapshot.hash).exists())
    }

    @Test fun largeOriginalUsesOneVerifiedBlobAndFailedRepeatedShareKeepsEarlierGrant() = fixture { context ->
        val file = File(context.root, "large.txt")
        RandomAccessFile(file, "rw").use { it.setLength(40L * 1024 * 1024); it.seek(it.length() - 1); it.write(42) }
        val hash = digest(file)
        val source = OriginalSnapshot(file, hash, file.length(), "Large original.txt", "text/plain")
        val first = OriginalShares.prepare(context, source, CancellationSignal())
        OriginalShares.claim(first)
        OriginalShares.finish(first, true)
        val publishedInode = Os.stat(blob(first, hash).path).st_ino
        val second = OriginalShares.prepare(context, source, CancellationSignal())
        assertEquals(first.uri, second.uri)
        OriginalShares.claim(second)
        OriginalShares.finish(second, false)
        val payload = blob(first, hash)
        assertNotEquals(Os.stat(file.path).st_ino, Os.stat(payload.path).st_ino)
        assertEquals(publishedInode, Os.stat(payload.path).st_ino)
        assertEquals(hash, digest(payload))
        assertEquals(1, payload.parentFile!!.listFiles()!!.size)
        OriginalShares.open(context, first.uri, "r").use { assertEquals(file.length(), it.statSize) }
        assertEquals(hash, digest(file))
    }

    @Test fun exactCopyUsesBoundedReadsAndRejectsShortExtraOrChangedBytes() {
        val bytes = ByteArray(2 * 64 * 1024 + 17) { (it % 251).toByte() }
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
        var largestRead = 0
        val input = object : java.io.ByteArrayInputStream(bytes) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                largestRead = maxOf(largestRead, length)
                return super.read(buffer, offset, minOf(length, 997)) // Real short reads are legal.
            }
        }
        val output = java.io.ByteArrayOutputStream()
        OriginalShares.copyExact(input, output, bytes.size.toLong(), hash) {}
        assertArrayEquals(bytes, output.toByteArray())
        assertTrue(largestRead in 1..(64 * 1024))
        for (wrong in listOf(bytes.copyOf(bytes.size - 1), bytes + byteArrayOf(1), bytes.copyOf().apply { this[0] = 9 })) {
            val unpublished = java.io.ByteArrayOutputStream()
            assertThrows(java.io.IOException::class.java) {
                OriginalShares.copyExact(java.io.ByteArrayInputStream(wrong), unpublished, bytes.size.toLong(), hash) {}
            }
            assertTrue(unpublished.size() <= bytes.size)
        }
    }

    @Test fun failedDigestNeverPublishesAndRemovesItsStagingCopy() = fixture { context ->
        val file = File(context.root, "mismatch.txt").apply { writeBytes(ByteArray(150_000) { 42 }) }
        val actual = digest(file)
        val source = OriginalSnapshot(file, "0".repeat(64), file.length(), file.name, "text/plain")
        assertThrows(java.io.IOException::class.java) { OriginalShares.prepare(context, source, CancellationSignal()) }
        assertEquals(actual, digest(file))
        assertTrue(File(context.filesDir, "original-shares").walkTopDown().none { it.isFile })
        val pending = File(context.filesDir, "original-shares/pending").apply { mkdirs() }
        val abandoned = File(pending, "copy-abandoned.part").apply { writeText("interrupted prior process") }
        OriginalShares.prune(context)
        assertFalse(abandoned.exists())
    }

    @Test fun canceledActiveCopyDoesNotBlockExistingReceiverOrPruneItsStaging() = fixture { context ->
        val saved = File(context.root, "saved.txt").apply { writeText("Earlier receiver ${UUID.randomUUID()}") }
        val oldSource = OriginalSnapshot(saved, digest(saved), saved.length(), saved.name, "text/plain")
        val old = OriginalShares.prepare(context, oldSource, CancellationSignal())
        OriginalShares.claim(old); OriginalShares.finish(old, true)
        val sourceFile = File(context.root, "copying.txt").apply { writeBytes(ByteArray(256 * 1024) { (it % 127).toByte() }) }
        val source = OriginalSnapshot(sourceFile, digest(sourceFile), sourceFile.length(), sourceFile.name, "text/plain")
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val signal = CancellationSignal()
        val executor = java.util.concurrent.Executors.newFixedThreadPool(2)
        val staging = File(context.filesDir, "original-shares/pending")
        val copying = executor.submit<OriginalShares.Ticket> {
            var held = false
            OriginalShares.prepare(context, source, signal) {
                if (!held && staging.listFiles().orEmpty().any { it.length() > 0 }) {
                    held = true; entered.countDown(); check(release.await(15, TimeUnit.SECONDS))
                }
            }
        }
        try {
            assertTrue(entered.await(15, TimeUnit.SECONDS))
            val size = staging.listFiles().orEmpty().single().length()
            assertTrue(size in 1 until source.bytes)
            executor.submit {
                OriginalShares.prune(context)
                assertEquals(size, staging.listFiles().orEmpty().single().length())
                val resolver = ContentResolver.wrap(OriginalShareProvider().apply {
                    attachInfo(context, android.content.pm.ProviderInfo().apply {
                        authority = context.packageName + ".originals"; exported = false; grantUriPermissions = true
                    })
                })
                resolver.openFileDescriptor(old.uri, "r")!!.use { descriptor ->
                    ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { assertEquals(saved.readText(), it.readBytes().toString(Charsets.UTF_8)) }
                }
                assertEquals("text/plain", resolver.getType(old.uri))
                resolver.query(old.uri, arrayOf(OpenableColumns.SIZE), null, null, null)!!.use {
                    assertTrue(it.moveToFirst()); assertEquals(oldSource.bytes, it.getLong(0))
                }
            }.get(15, TimeUnit.SECONDS) // Must finish while the other copy is still held.
            signal.cancel(); release.countDown()
            val failure = assertThrows(java.util.concurrent.ExecutionException::class.java) { copying.get(15, TimeUnit.SECONDS) }
            assertTrue(failure.cause is android.os.OperationCanceledException)
            assertTrue(staging.listFiles().orEmpty().isEmpty())
            assertFalse(File(context.filesDir, "original-shares/blobs/${source.hash}").exists())
            assertEquals(oldSource.hash, digest(blob(old, oldSource.hash)))
            assertEquals(source.hash, digest(sourceFile))
        } finally { signal.cancel(); release.countDown(); executor.shutdown(); assertTrue(executor.awaitTermination(15, TimeUnit.SECONDS)) }
    }

    @Test fun concurrentSameHashPreparationCopiesOnceAndKeepsBothReservations() = fixture { context ->
        val file = File(context.root, "same.txt").apply { writeBytes(ByteArray(256 * 1024) { (it % 239).toByte() }) }
        val source = OriginalSnapshot(file, digest(file), file.length(), file.name, "text/plain")
        val entered = CountDownLatch(1); val waiting = CountDownLatch(1); val release = CountDownLatch(1)
        val executor = java.util.concurrent.Executors.newFixedThreadPool(2)
        val signal = CancellationSignal()
        val staging = File(context.filesDir, "original-shares/pending")
        val first = executor.submit<OriginalShares.Ticket> {
            var held = false
            OriginalShares.prepare(context, source, signal) {
                if (!held && staging.listFiles().orEmpty().any { it.length() > 0 }) {
                    held = true; entered.countDown(); check(release.await(15, TimeUnit.SECONDS))
                }
            }
        }
        var one: OriginalShares.Ticket? = null; var two: OriginalShares.Ticket? = null
        try {
            assertTrue(entered.await(15, TimeUnit.SECONDS))
            val second = executor.submit<OriginalShares.Ticket> {
                var checks = 0
                OriginalShares.prepare(context, source, signal) { if (++checks >= 2) waiting.countDown() }
            }
            assertTrue(waiting.await(15, TimeUnit.SECONDS))
            assertEquals(1, staging.listFiles().orEmpty().size)
            release.countDown()
            val firstTicket = first.get(15, TimeUnit.SECONDS).also { one = it }
            val secondTicket = second.get(15, TimeUnit.SECONDS).also { two = it }
            assertEquals(firstTicket.uri, secondTicket.uri)
            val payload = blob(firstTicket, source.hash)
            assertEquals(1, payload.parentFile!!.listFiles()!!.size)
            assertEquals(source.hash, digest(payload)); assertEquals(source.hash, digest(file))
            OriginalShares.finish(firstTicket, false)
            assertTrue(payload.exists()) // The other caller still owns its preparation.
            OriginalShares.finish(secondTicket, false)
            assertFalse(payload.exists())
        } finally {
            signal.cancel(); release.countDown(); executor.shutdown(); assertTrue(executor.awaitTermination(15, TimeUnit.SECONDS))
            one?.let { OriginalShares.finish(it, false) }; two?.let { OriginalShares.finish(it, false) }
        }
    }

    @Test fun sameLengthCorruptionInvalidatesTheVerifiedBlobWithoutDeletingEarlierRecord() = fixture { context ->
        val file = File(context.root, "integrity.txt").apply { writeText("Immutable admitted original ${UUID.randomUUID()}") }
        val source = OriginalSnapshot(file, digest(file), file.length(), file.name, "text/plain")
        val first = OriginalShares.prepare(context, source, CancellationSignal())
        OriginalShares.claim(first); OriginalShares.finish(first, true)
        val payload = blob(first, source.hash)
        val modified = payload.lastModified()
        RandomAccessFile(payload, "rw").use { it.write(0) }
        assertTrue(payload.setLastModified(modified - 2_000)) // Deterministic stamp invalidation, no sleep/granularity assumption.
        assertNotEquals(modified, payload.lastModified())
        assertThrows(java.io.IOException::class.java) { OriginalShares.prepare(context, source, CancellationSignal()) }
        assertTrue(first.recordFile.exists()); assertTrue(payload.exists())
        assertEquals(source.hash, digest(file))
        assertTrue(File(context.filesDir, "original-shares/pending").listFiles().orEmpty().isEmpty())
    }

    @Test fun previousBootCleanupPreservesOpenDescriptorsAndUnknownBootGrants() = fixture { context ->
        val file = File(context.root, "held.txt").apply { writeText("Held original ${UUID.randomUUID()}") }
        val source = OriginalSnapshot(file, digest(file), file.length(), file.name, "text/plain")
        val ticket = OriginalShares.prepare(context, source, CancellationSignal())
        OriginalShares.claim(ticket); OriginalShares.finish(ticket, true)
        OriginalShares.open(context, ticket.uri, "r").use { descriptor ->
            // No real boot/grant is changed; only this isolated fixture's store is pruned.
            val directory = ticket.recordFile.parentFile!!.parentFile!!
            val unknown = File(directory.parentFile, "boot-unknown")
            assertTrue(unknown.isDirectory || unknown.mkdirs())
            File(unknown, "keep").writeText("Unknown boot identity is not expiry evidence")
            OriginalShares.prune(context, "boot-unknown")
            assertTrue(blob(ticket, source.hash).exists())
            val different = if (directory.name == "boot-0") "boot-1" else "boot-0"
            OriginalShares.prune(context, different)
            if (directory.name != "boot-unknown") assertFalse(directory.exists())
            assertTrue(unknown.exists())
            ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { assertEquals(file.readText(), it.readBytes().toString(Charsets.UTF_8)) }
        }
    }

    @Test fun absentSharingStorageIsEmptyButUnavailableStorageIsNot() = fixture { context ->
        val root = File(context.filesDir, "original-shares")
        assertFalse(root.exists())
        OriginalShares.prune(context, "boot-unknown")
        assertFalse(root.exists())
        val retained = "Sharing storage must not be treated as an empty directory".toByteArray()
        root.writeBytes(retained)
        assertThrows(java.io.IOException::class.java) { OriginalShares.prune(context, "boot-unknown") }
        assertArrayEquals(retained, root.readBytes())
    }

    @Test fun claimedUnknownBootRecordKeepsTheGlobalBlobAfterKnownRecordsExpire() = fixture { context ->
        val file = File(context.root, "unknown.txt").apply { writeText("Unknown boot original ${UUID.randomUUID()}") }
        val source = OriginalSnapshot(file, digest(file), file.length(), file.name, "text/plain")
        val ticket = OriginalShares.prepare(context, source, CancellationSignal())
        OriginalShares.claim(ticket); OriginalShares.finish(ticket, true)
        val payload = blob(ticket, source.hash)
        val inode = Os.stat(payload.path).st_ino
        val root = ticket.recordFile.parentFile!!.parentFile!!.parentFile!!
        val record = ticket.recordFile.readBytes()
        // Persisted-record fixture only: no real boot identity, grants or global settings are changed.
        val unknown = File(root, "boot-unknown/records").apply { mkdirs() }
        File(unknown, ticket.recordFile.name).writeBytes(record)
        val known = File(root, "boot-0/records").apply { mkdirs() }
        File(known, ticket.recordFile.name).writeBytes(record)
        fun assertRetained() {
            assertArrayEquals(record, ticket.recordFile.readBytes())
            assertArrayEquals(record, File(unknown, ticket.recordFile.name).readBytes())
            assertArrayEquals(record, File(known, ticket.recordFile.name).readBytes())
            assertEquals(source.hash, digest(file))
            assertEquals(source.hash, digest(payload))
            assertEquals(inode, Os.stat(payload.path).st_ino)
            OriginalShares.open(context, ticket.uri, "r").use { assertEquals(source.bytes, it.statSize) }
        }
        // Fail both initial enumeration and the later complete reference inventory before blob pruning.
        for ((unavailable, failAt) in listOf(root to 1, root to 2, unknown to 3)) {
            var visits = 0
            assertThrows(java.io.IOException::class.java) {
                OriginalShares.prune(context, "boot-unknown") { directory ->
                    if (directory == unavailable && ++visits == failAt) null else directory.listFiles()
                }
            }
            assertEquals(failAt, visits)
            assertRetained()
        }
        // An entry that disappears after enumeration is unknown, not a non-directory to ignore.
        assertThrows(java.io.IOException::class.java) {
            OriginalShares.prune(context, "boot-unknown") { directory ->
                val entries = directory.listFiles()
                if (directory == root) requireNotNull(entries) + File(root, "boot-9000000000") else entries
            }
        }
        assertRetained()
        val originalBoot = ticket.uri.pathSegments[0]
        val nextBoot = listOf("boot-1", "boot-2").first { it != originalBoot }
        OriginalShares.prune(context, nextBoot)
        assertFalse(known.parentFile!!.exists())
        assertTrue(File(unknown, ticket.recordFile.name).exists())
        assertEquals(1, payload.parentFile!!.listFiles()!!.size)
        assertEquals(inode, Os.stat(payload.path).st_ino)
        assertEquals(source.hash, digest(file))
        val uri = Uri.Builder().scheme("content").authority(ticket.uri.authority)
            .appendPath("boot-unknown").appendPath(ticket.uri.lastPathSegment).build()
        OriginalShares.open(context, uri, "r").use { descriptor ->
            ParcelFileDescriptor.AutoCloseInputStream(descriptor).use {
                assertEquals(file.readText(), it.readBytes().toString(Charsets.UTF_8))
            }
        }
    }

    @Test fun pendingAndAbandonedAtomicWritesAreCleanedWithoutDeletingClaimedSibling() = fixture { context ->
        val file = File(context.root, "pending.txt").apply { writeText("Pending ${UUID.randomUUID()}") }
        val snapshot = OriginalSnapshot(file, digest(file), file.length(), file.name, "text/plain")
        val pending = OriginalShares.prepare(context, snapshot, CancellationSignal())
        OriginalShares.finish(pending, false)
        assertFalse(pending.recordFile.exists()); assertFalse(blob(pending, snapshot.hash).exists())
        val first = OriginalShares.prepare(context, snapshot, CancellationSignal())
        OriginalShares.claim(first); OriginalShares.finish(first, true)
        val sibling = OriginalShares.prepare(context, snapshot.copy(name = "Other name.txt"), CancellationSignal())
        OriginalShares.finish(sibling, false)
        assertTrue(first.recordFile.exists()); assertFalse(sibling.recordFile.exists())
        assertTrue(blob(first, snapshot.hash).exists())
        val orphan = File(first.recordFile.parentFile, "${"f".repeat(64)}.json.new").apply { writeText("unfinished") }
        OriginalShares.prune(context)
        assertFalse(orphan.exists()); assertTrue(first.recordFile.exists())
    }

    @Test fun markdownAdmissionSharesTheOriginalWithoutReopeningTheProvider() = fixture { scoped ->
        val file = File(scoped.root, "input").apply { writeText("Plain authored bytes") }
        var name = "Original.md"
        var mime = "text/plain"
        var opens = 0
        val resolver = ContentResolver.wrap(object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = mime
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor =
                MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME), 1).apply { addRow(arrayOf(name)) }
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                opens++; return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            override fun insert(uri: Uri, values: ContentValues?): Uri? = error("No mutation")
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = error("No mutation")
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = error("No mutation")
        })
        val context = object : ContextWrapper(scoped) {
            override fun getApplicationContext(): Context = this
            override fun getContentResolver() = resolver
        }
        DocumentSources(context, persistedRead = { false }, findMediaUri = { _, _ -> null }).use { sources ->
            for (pair in listOf("Original.md" to "text/plain", "Original.markdown" to "text/markdown")) {
                name = pair.first; mime = pair.second
                sources.open(Uri.parse("content://fixture-original/input"), CopySettings(enabled = false), CancellationSignal()).use {
                    assertEquals("text/markdown", it.session.info.mimeType)
                    assertEquals("text/markdown", it.originalMimeType)
                    val opened = opens
                    val ticket = OriginalShares.prepare(context, original(it), CancellationSignal())
                    OriginalShares.claim(ticket); OriginalShares.finish(ticket, false)
                    assertEquals("Sharing must not reacquire the provider", opened, opens)
                }
            }
        }
    }

    @Test fun externalReceiverGetsExactReadGrantAndCannotReadAnotherRecord() = fixture { scoped ->
        val target = instrumentation.targetContext
        val display = requireNotNull(InstrumentationRegistry.getArguments().getString("alldocDisplayId")?.toIntOrNull())
        require(display > 0) { "Cross-UID receiver requires its explicit physical test display" }
        val file = File(scoped.root, "Receiver 名.md").apply { writeText("# Receiver ${UUID.randomUUID()}\n\n**Original**\n") }
        val source = OriginalSnapshot(file, digest(file), file.length(), file.name, "text/markdown")
        val ticket = OriginalShares.prepare(target, source, CancellationSignal())
        var other: OriginalShares.Ticket? = null
        var finished = false
        var primary: Throwable? = null
        try {
            val second = OriginalShares.prepare(target, source.copy(name = "Ungrantable-${UUID.randomUUID()}.md"), CancellationSignal())
            other = second
            OriginalShares.claim(ticket); OriginalShares.claim(second)
            val latch = CountDownLatch(1)
            var result: Bundle? = null
            val reporter = object : ResultReceiver(Handler(Looper.getMainLooper())) {
                override fun onReceiveResult(code: Int, data: Bundle) { result = data; latch.countDown() }
            }
            val send = ticket.intent().apply {
                component = ComponentName(instrumentation.context.packageName,
                    "app.smallthingz.alldoc.sharefixture.OriginalShareReceiverActivity")
                putExtra("report", reporter); putExtra("ungranted", second.uri)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            target.startActivity(send, ActivityOptions.makeBasic().setLaunchDisplayId(display).toBundle())
            OriginalShares.finish(ticket, true); OriginalShares.finish(second, true); finished = true
            assertTrue("Receiver did not report", latch.await(15, TimeUnit.SECONDS))
            val actual = requireNotNull(result)
            assertNull(actual.getString("failure"))
            assertNotEquals(android.os.Process.myUid(), actual.getInt("uid"))
            assertEquals(display, actual.getInt("display"))
            assertEquals(source.hash, actual.getString("hash")); assertEquals(source.hash, actual.getString("reopenedHash"))
            assertEquals(source.name, actual.getString("name")); assertEquals(source.bytes, actual.getLong("size"))
            assertEquals(source.mime, actual.getString("mime")); assertEquals(source.mime, actual.getString("intentMime"))
            assertTrue(actual.getBoolean("writeDenied")); assertTrue(actual.getBoolean("otherDenied"))
        } catch (failure: Throwable) { primary = failure; throw failure }
        finally {
            var cleanupFailure: Throwable? = null
            fun cleanup(action: () -> Unit) {
                try { action() } catch (failure: Throwable) {
                    val first = cleanupFailure
                    if (first == null) cleanupFailure = failure else first.addSuppressed(failure)
                }
            }
            // Only these nonce-authored records/payload, after revoking their exact test grants.
            cleanup { target.revokeUriPermission(ticket.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            other?.let { cleanup { target.revokeUriPermission(it.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } }
            if (!finished) {
                cleanup { OriginalShares.finish(ticket, false) }
                other?.let { cleanup { OriginalShares.finish(it, false) } }
            }
            cleanup { AtomicFile(ticket.recordFile).delete(); assertFalse(ticket.recordFile.exists()) }
            other?.let { cleanup { AtomicFile(it.recordFile).delete(); assertFalse(it.recordFile.exists()) } }
            cleanup {
                val payload = blob(ticket, source.hash)
                if (payload.exists()) { assertEquals(source.hash, digest(payload)); assertTrue(payload.delete()) }
            }
            cleanupFailure?.let { failure -> primary?.addSuppressed(failure) ?: throw failure }
        }
    }
}
