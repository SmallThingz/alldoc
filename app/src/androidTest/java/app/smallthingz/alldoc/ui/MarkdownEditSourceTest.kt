package app.smallthingz.alldoc.ui

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.core.DocumentParser
import app.smallthingz.alldoc.editing.MarkdownDraftStore
import app.smallthingz.alldoc.sources.TransientDocument
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class MarkdownEditSourceTest {
    @Test fun editingCopiesTheAdmittedSourceBytesAndRejectsDisplacedIdentity() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            val originalBytes = byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()) +
                "# Exact source\r\n\r\n**Keep Markdown**, Unicode \u03bb, and trailing spaces.  \r\n".toByteArray(Charsets.UTF_8)
            val original = File(fixture.context.root, "Owned-source.md").apply { writeBytes(originalBytes) }
            fixture.launch()
            fixture.act { it.open(Uri.fromFile(original), mimeHint = "text/markdown") }
            fixture.await { !it.loading && it.info?.format == "md" }
            var identity = 0L
            var hash: String? = null
            fixture.act { identity = it.documentId; hash = it.documentHash; assertTrue(it.canEditMarkdown) }
            val copied = runBlocking { withContext(Dispatchers.Main) { fixture.reader.readMarkdownEditSource(identity) } }
            assertNotNull(copied)
            assertArrayEquals(originalBytes, copied!!.bytes)
            assertEquals(hash, copied.sourceHash)
            assertEquals(original.name, copied.name)

            // A later external change cannot silently become the editor's admitted source.
            val externalBytes = "# Changed after opening\n".toByteArray()
            original.writeBytes(externalBytes)
            val stillAdmitted = runBlocking { withContext(Dispatchers.Main) { fixture.reader.readMarkdownEditSource(identity) } }
            assertArrayEquals(originalBytes, requireNotNull(stillAdmitted).bytes)
            assertArrayEquals("Source acquisition must not rewrite the original", externalBytes, original.readBytes())

            val next = File(fixture.context.root, "Next-source.md").apply { writeText("# Next\n") }
            fixture.act { it.open(Uri.fromFile(next), mimeHint = "text/markdown") }
            fixture.await { !it.loading && it.info?.format == "md" && it.documentId != identity }
            val stale = runBlocking { withContext(Dispatchers.Main) { fixture.reader.readMarkdownEditSource(identity) } }
            assertNull("A retained Edit action cannot acquire the replacement document", stale)
        }
    }

    @Test fun verifiedRetainedReopenResumesEditedDraftWithoutClaimingAnotherOriginal() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            val body = "# Retained edit identity\n\nOwned fixture " + java.util.UUID.randomUUID() + "\n"
            val originalBytes = body.toByteArray(Charsets.UTF_8)
            TransientDocument(body, "Retained-edit.md").use { original ->
                fixture.launch()
                fixture.act { it.open(original.uri, mimeHint = "text/markdown") }
                fixture.await { !it.loading && it.info?.format == "md" }
                val first = runBlocking { withContext(Dispatchers.Main) {
                    requireNotNull(fixture.reader.readMarkdownEditSource(fixture.reader.documentId))
                } }
                val retainedUri = requireNotNull(first.importUri)
                assertEquals(original.uri.toString(), first.sourceUri)
                assertNull("A fresh external original is not an owned-input admission", first.ownedImport)
                assertArrayEquals(originalBytes, first.bytes)
                fixture.stateBarrier()
                val metadata = requireNotNull(fixture.store.get(first.sourceHash)).metadata
                assertNull("A transient source must not be persisted as a durable reopen target", metadata.sourceUri)
                assertEquals(retainedUri, metadata.importUri)
                assertEquals(first.sourceHash, fixture.activeHash())

                val draftsRoot = File(fixture.context.filesDir, "owned-retained-edit-drafts")
                val drafts = MarkdownDraftStore(draftsRoot)
                val draft = drafts.create(first)
                val edited = drafts.checkpoint(draft.id, draft.revision, body + "QAKM731")
                val checkpoint = File(draftsRoot, "${draft.id}.draft")
                val checkpointBytes = checkpoint.readBytes()

                fixture.launch(resume = true)
                fixture.await { !it.loading && it.documentHash == first.sourceHash && it.info?.format == "md" }
                val reopened = runBlocking { withContext(Dispatchers.Main) {
                    requireNotNull(fixture.reader.readMarkdownEditSource(fixture.reader.documentId))
                } }
                assertEquals("The real retained-only reader reopen has no original URI", retainedUri, reopened.sourceUri)
                assertNull(reopened.importUri)
                assertEquals(retainedUri, requireNotNull(reopened.ownedImport).uri)
                assertArrayEquals("Reader bytes remain the original, not the edited checkpoint", originalBytes, reopened.bytes)
                val restored = MarkdownDraftStore(draftsRoot).create(reopened)
                assertEquals(edited.id, restored.id)
                assertEquals(edited.revision, restored.revision)
                assertEquals(edited.source, restored.source)
                assertEquals(body + "QAKM731", restored.text)
                assertArrayEquals("Resuming must not rewrite the edited checkpoint", checkpointBytes, checkpoint.readBytes())

                // Equal content may reuse B, but a distinct incoming C must retain its own identity.
                TransientDocument(body, "Retained-edit.md").use { other ->
                    fixture.act { it.open(other.uri, mimeHint = "text/markdown") }
                    fixture.await { !it.loading && it.documentHash == first.sourceHash && it.info?.format == "md" }
                    val distinct = runBlocking { withContext(Dispatchers.Main) {
                        requireNotNull(fixture.reader.readMarkdownEditSource(fixture.reader.documentId))
                    } }
                    assertNotEquals(original.uri, other.uri)
                    assertEquals(other.uri.toString(), distinct.sourceUri)
                    assertEquals(retainedUri, distinct.importUri)
                    assertNull("Reusing a copy by hash does not prove the incoming source is owned", distinct.ownedImport)
                    val newDraft = MarkdownDraftStore(draftsRoot).create(distinct)
                    assertNotEquals(edited.id, newDraft.id)
                    assertEquals(body, newDraft.text)
                    assertArrayEquals(checkpointBytes, checkpoint.readBytes())
                    assertEquals(setOf(edited.id, newDraft.id), drafts.list().map { it.id }.toSet())
                }
            }
        }
    }

    @Test fun oversizedMarkdownRemainsReadableWithoutAnEditableExcerpt() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            val bytes = ByteArray(DocumentParser.TEXT_LIMIT + 1) { '\n'.code.toByte() }
            val original = File(fixture.context.root, "Owned-large.md").apply { writeBytes(bytes) }
            fixture.launch()
            fixture.act { it.open(Uri.fromFile(original), mimeHint = "text/markdown") }
            fixture.await { !it.loading && it.info?.format == "md" }
            var identity = 0L
            fixture.act { identity = it.documentId }
            val failure = try {
                runBlocking { withContext(Dispatchers.Main) { fixture.reader.readMarkdownEditSource(identity) } }
                fail("The editor must not substitute the reader excerpt for complete source")
                null
            } catch (expected: IOException) { expected }
            assertTrue(requireNotNull(failure).message.orEmpty().contains("512 KiB"))
            fixture.act { assertNull(it.error); assertEquals(identity, it.documentId); assertNotNull(it.info) }
            assertArrayEquals(bytes, original.readBytes())
        }
    }
}
