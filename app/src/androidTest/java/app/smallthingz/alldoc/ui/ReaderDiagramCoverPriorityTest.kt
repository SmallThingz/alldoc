package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Color
import androidx.lifecycle.viewModelScope
import android.net.Uri
import android.os.CancellationSignal
import android.os.Looper
import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.engine.DocumentSession
import app.smallthingz.alldoc.sources.PreparedDocument
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.state.DocumentMetadata
import app.smallthingz.alldoc.state.DocumentState
import app.smallthingz.alldoc.state.DocumentViewMode
import app.smallthingz.alldoc.state.StoredDocument
import app.smallthingz.alldoc.state.TextPosition
import app.smallthingz.alldoc.state.ViewportState
import app.smallthingz.alldoc.theme.ImageTreatment
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor

class ReaderDiagramCoverPriorityTest {
    @Test fun readerOpenDoesNotRenderHiddenDiagramCovers() {
        val sources = listOf(
            "# Ordinary Markdown\n\nA useful styled cover." to 1,
            "```kotlin\nval mermaid = 1\n```" to 1,
            "```mermaid\nflowchart LR\n A --> B\n```" to 0,
            "```mmd\nflowchart LR\n A --> B\n```" to 0,
            "```dot\ndigraph { a -> b }\n```" to 0,
        )
        val cachedSource = "# Cached Markdown\n\nA useful styled cover."
        val cases = sources.map { (source, covers) -> Triple(source, covers, "missing") } +
            listOf("valid", "corrupt", "narrow", "other-source", "plain-interpretation", "other-interpretation", "legacy-rich", "old-renderer").map {
                Triple(cachedSource, if (it == "valid") 0 else 1, it)
            }
        for ((source, expectedCovers, cachedCase) in cases) ReaderPersistenceTest().Fixture().use { fixture ->
            val input = File(fixture.context.root, "owned-cover-priority.md").apply { writeText(source) }
            val original = input.readBytes()
            val hash = MessageDigest.getInstance("SHA-256").digest(original).toHexString()
            val flow = MarkdownDocument.parse(source)
            val covers = AtomicInteger()
            fun newSession() = object : DocumentSession {
                override val info = DocumentInfo(input.name, "text/markdown", "md", 1, true,
                    "SEMANTIC_LAYOUT", reflowable = true, continuous = true)
                override fun markdown(signal: CancellationSignal): MarkdownDocument {
                    check(Looper.myLooper() != Looper.getMainLooper())
                    signal.throwIfCanceled()
                    return flow
                }
                override fun text(signal: CancellationSignal) = flow.exportText().also { signal.throwIfCanceled() }
                override fun json(signal: CancellationSignal) = flow.toJson().also { signal.throwIfCanceled() }
                override fun renderCover(index: Int, width: Int, height: Int, signal: CancellationSignal): Bitmap {
                    check(Looper.myLooper() != Looper.getMainLooper())
                    signal.throwIfCanceled()
                    covers.incrementAndGet()
                    return Bitmap.createBitmap(width, minOf(height, 64), Bitmap.Config.ARGB_8888)
                }
                override fun renderPage(index: Int, width: Int, settings: ThemeSettings,
                    signal: CancellationSignal): Bitmap = error("A reading flow must not request a full-page export")
                override fun close() = Unit
            }
            val uri = Uri.fromFile(input)
            val opener: suspend (CopySettings?, CancellationSignal) -> PreparedDocument = { _, signal ->
                signal.throwIfCanceled()
                val session = newSession()
                PreparedDocument(hash, input.length(), input.name, session.info.mimeType, session, uri, null)
            }
            val folder = File(fixture.context.cacheDir, DocumentPreviews.RECENT_CACHE_DIRECTORY).apply { mkdirs() }
            val coverFile = File(folder, "${DocumentPreviews.key(hash, "text/markdown")}.png")
            val preserved = linkedMapOf<File, ByteArray>()
            if (cachedCase != "missing") {
                val seedFolder = if (cachedCase == "old-renderer")
                    File(fixture.context.cacheDir, "previews-v10-renderer1").apply { mkdirs() } else folder
                val seedKey = when (cachedCase) {
                    "other-source" -> DocumentPreviews.key(MessageDigest.getInstance("SHA-256")
                        .digest("Other authored bytes".toByteArray()).toHexString(), "text/markdown")
                    "plain-interpretation" -> DocumentPreviews.key(hash, "text/plain")
                    "other-interpretation" -> DocumentPreviews.key(hash, "application/epub+zip")
                    "legacy-rich", "old-renderer" -> hash
                    else -> DocumentPreviews.key(hash, "text/markdown")
                }
                val seedFile = File(seedFolder, "$seedKey.png")
                val seed = if (cachedCase == "other-interpretation") DocumentPreviews.text(source)
                    else Bitmap.createBitmap(DocumentPreviews.WIDTH - if (cachedCase == "narrow") 1 else 0,
                        64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
                try { DocumentPreviews.write(seedFolder, seedFile, seed, emptyList(), fontDependency = PreviewFontDependency.NONE) } finally { seed.recycle() }
                val pair = listOf(seedFile, DocumentPreviews.regionsFile(seedFile))
                if (cachedCase == "corrupt") pair.last().let { metadata ->
                    metadata.writeBytes(metadata.readBytes().apply { this[lastIndex] = (last().toInt() xor 1).toByte() })
                } else if (cachedCase != "narrow" && cachedCase != "legacy-rich") pair.forEach { preserved[it] = it.readBytes() }
            }
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val published = CountDownLatch(1)
            var blocker: DocumentPreviews? = null
            var launched = false
            fun drainWorker() {
                val drained = CountDownLatch(1)
                val worker = DocumentPreviews::class.java.getDeclaredField("worker").apply { isAccessible = true }.get(null) as Executor
                worker.execute { drained.countDown() }
                fixture.await(allowError = true) { drained.count == 0L }
            }
            try {
                fixture.launch(width = 0)
                launched = true
                if (cachedCase == "valid") {
                    blocker = DocumentPreviews({
                        entered.countDown(); release.await()
                        File(fixture.context.root, "owned-preview-blocker")
                    }) { _, image, _ -> image.recycle() }
                    blocker.saveText(DocumentPreviews.key("f".repeat(64), "text/plain"), "Owned earlier preview", fontDependency = PreviewFontDependency.NONE)
                    fixture.await(allowError = true) { entered.count == 0L }
                }
            fixture.act { reader ->
                reader.viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    reader.changes.first { !reader.loading && reader.text != null && !reader.textLoading }
                    published.countDown()
                }
                // Retained model viewport can outlive Home's worker demand. A fast
                // foreground return must not restart that old hidden viewport.
                val documents = ReaderModel::class.java.getDeclaredField("recentPreviewDocuments").apply { isAccessible = true }
                val hashes = ReaderModel::class.java.getDeclaredField("recentPreviewHashes").apply { isAccessible = true }
                documents.set(reader, listOf(StoredDocument(hash,
                    DocumentMetadata(input.name, "text/markdown", input.length(), uri.toString()), DocumentState(), 0)))
                hashes.set(reader, listOf(hash))
                ReaderModel::class.java.declaredMethods.single { it.name == "openDocument" }
                    .apply { isAccessible = true }.invoke(reader, uri, null, opener)
                assertTrue("Open clears the model's stale Home document viewport", (documents.get(reader) as List<*>).isEmpty())
                assertTrue("Open clears stale explicit Home preview demand", (hashes.get(reader) as List<*>).isEmpty())
                reader.setAppVisible(false)
                reader.setAppVisible(true)
                assertTrue("Foreground return cannot restore hidden Home demand", (hashes.get(reader) as List<*>).isEmpty())
            }
            fixture.await { !it.loading && it.text != null && !it.textLoading && published.count == 0L }
            lateinit var extraction: Job
            fixture.act { reader ->
                val task = ReaderModel::class.java.getDeclaredField("extracting").apply { isAccessible = true }.get(reader)
                extraction = task.javaClass.getDeclaredField("job").apply { isAccessible = true }.get(task) as Job
            }
            if (cachedCase == "valid") {
                assertEquals("Readable text was notified before the blocked preview worker was released", 1L, release.count)
                assertEquals("The queued lookup cannot generate an eager cover", 0, covers.get())
                assertFalse("Optional cache work remains pending after text publication", extraction.isCompleted)
            }
            release.countDown()
            runBlocking { withTimeout(15_000) { extraction.join() } }
            drainWorker()
            fixture.act { reader ->
                assertFalse("Reading must complete normally", extraction.isCancelled)
                assertNull(reader.error)
                assertEquals(flow.plainText, reader.text)
                assertSame("Cover scheduling cannot replace the authored reading flow", flow, reader.markdown)
                assertEquals("Expected eager cover count for $cachedCase", expectedCovers, covers.get())
            }
            assertArrayEquals("Cover scheduling must preserve the original document", original, input.readBytes())
            preserved.forEach { (file, bytes) -> assertArrayEquals("Cache hit/miss preserves ${file.name}", bytes, file.readBytes()) }
            if (expectedCovers == 1) {
                val saved = requireNotNull(DocumentPreviews.readCached(coverFile, minimumWidth = DocumentPreviews.WIDTH))
                try { assertEquals(DocumentPreviews.WIDTH, saved.image.width) } finally { saved.recycle() }
            }
            if (cachedCase == "other-interpretation") {
                val styledPair = listOf(coverFile, DocumentPreviews.regionsFile(coverFile)).associateWith(File::readBytes)
                fixture.launch(width = 0) // A new model and session must reuse the newly generated Markdown cover.
                fixture.act { reader ->
                    ReaderModel::class.java.declaredMethods.single { it.name == "openDocument" }
                        .apply { isAccessible = true }.invoke(reader, uri, null, opener)
                }
                fixture.await { !it.loading && it.text != null && !it.textLoading }
                lateinit var repeated: Job
                fixture.act { reader ->
                    val task = ReaderModel::class.java.getDeclaredField("extracting").apply { isAccessible = true }.get(reader)
                    repeated = task.javaClass.getDeclaredField("job").apply { isAccessible = true }.get(task) as Job
                }
                fixture.await { repeated.isCompleted }
                fixture.act { reader ->
                    assertFalse(repeated.isCancelled); assertNull(reader.error)
                    assertEquals(flow.plainText, reader.text); assertSame(flow, reader.markdown)
                    assertEquals("Same bytes under EPUB miss once; a later Markdown open reuses its own cover", 1, covers.get())
                }
                drainWorker()
                styledPair.forEach { (file, bytes) -> assertArrayEquals(bytes, file.readBytes()) }
                assertArrayEquals(original, input.readBytes())
            }
            } finally {
                release.countDown()
                blocker?.close()
                if (launched) drainWorker()
            }
        }
    }

    @Test fun newStandaloneDiagramsUsePresentWithoutChangingOtherDefaultsOrGlobalAppearance() {
        val appearance = ThemeSettings(ReadingMode.SEPIA, ImageTreatment.KEEP)
        val cases = listOf(
            Triple(DocumentInfo("first.gv", "text/vnd.graphviz", "graphviz", 1, true, "DIAGRAM",
                supportsPageText = false), "digraph First { start -> done }", true),
            Triple(DocumentInfo("first.mmd", "text/vnd.mermaid", "mermaid", 1, true, "DIAGRAM",
                supportsPageText = false), "flowchart TD\n start --> done", true),
            Triple(DocumentInfo("ordinary.pdf", "application/pdf", "pdf", 1, true, "PAGES"),
                "%PDF-1.4 injected persistence fixture", false),
            Triple(DocumentInfo("embedded.md", "text/markdown", "md", 1, true, "SEMANTIC_LAYOUT",
                reflowable = true, continuous = true), "```mermaid\nflowchart LR\n A --> B\n```", false),
        )
        for ((info, source, present) in cases) ReaderPersistenceTest().Fixture().use { fixture ->
            val input = File(fixture.context.root, info.title).apply { writeText(source) }
            val original = input.readBytes()
            fixture.launch(width = 0, onCreate = { it.setAppearance(appearance) })
            val hash = openStateFixture(fixture, input, info)
            fixture.await {
                it.documentHash == hash && !it.loading &&
                    (!info.continuous || it.text != null && !it.textLoading)
            }
            val expected = DocumentState(appearance = appearance, horizontalPages = present)
            fixture.act { reader ->
                assertEquals("First view for ${info.title}", present, reader.horizontalPages)
                assertFalse("The default must not select Text", reader.textMode)
                assertEquals(expected.viewport, reader.viewport)
                assertEquals(expected.pageFraction, reader.pageFraction, 0f)
                assertEquals("Global appearance survives the view default", appearance, reader.settings)
                reader.flushDocumentState()
            }
            fixture.stateBarrier()
            assertEquals("The initial view is persisted for this hash", expected, fixture.store.get(hash)!!.state)
            assertArrayEquals(original, input.readBytes())
        }
    }

    @Test fun savedStandaloneNormalAndTextViewsKeepTheirPoseAcrossModelRecreation() {
        val globalAppearance = ThemeSettings(ReadingMode.SEPIA, ImageTreatment.KEEP)
        val savedAppearance = ThemeSettings(ReadingMode.ADAPTIVE, ImageTreatment.RECOLOR)
        val diagrams = listOf(
            DocumentInfo("saved.gv", "text/vnd.graphviz", "graphviz", 1, true, "DIAGRAM", supportsPageText = false) to
                "digraph Saved { start -> review; review -> done }",
            DocumentInfo("saved.mmd", "text/vnd.mermaid", "mermaid", 1, true, "DIAGRAM", supportsPageText = false) to
                "flowchart TD\n start --> review\n review --> done",
        )
        for ((info, source) in diagrams) for (mode in listOf(DocumentViewMode.PAGES, DocumentViewMode.TEXT))
            ReaderPersistenceTest().Fixture().use { fixture ->
                val input = File(fixture.context.root, info.title).apply { writeText(source) }
                val original = input.readBytes()
                val hash = MessageDigest.getInstance("SHA-256").digest(original).toHexString()
                val expected = DocumentState(viewport = ViewportState(2.25f, .2f, .8f, 3),
                    textPosition = TextPosition(7, .25f, 1.25f, 12, .4f), mode = mode,
                    appearance = savedAppearance, pageFraction = .375f, horizontalPages = false)
                fixture.store.open(hash, DocumentMetadata(input.name, info.mimeType, input.length(),
                    Uri.fromFile(input).toString()), expected)
                repeat(2) {
                    fixture.launch(width = 0, onCreate = { it.setAppearance(globalAppearance) })
                    assertEquals(hash, openStateFixture(fixture, input, info))
                    fixture.await {
                        it.documentHash == hash && !it.loading &&
                            (mode != DocumentViewMode.TEXT || it.text != null && !it.textLoading)
                    }
                    fixture.act { reader ->
                        assertFalse("A saved Normal layout wins over the diagram default", reader.horizontalPages)
                        assertEquals(mode == DocumentViewMode.TEXT, reader.textMode)
                        assertEquals(expected.page, reader.anchorPage)
                        assertEquals(expected.viewport, reader.viewport)
                        assertEquals(expected.pageFraction, reader.pageFraction, 0f)
                        assertEquals(expected.textPosition, reader.textPosition)
                        assertEquals("Saved appearance wins over the global default", savedAppearance, reader.settings)
                        reader.flushDocumentState()
                    }
                    fixture.stateBarrier()
                    assertEquals("Reopening must retain the complete saved state", expected, fixture.store.get(hash)!!.state)
                }
                assertArrayEquals(original, input.readBytes())
            }
    }

    /** Use the existing injected opener to test restoration without invoking a diagram renderer. */
    private fun openStateFixture(fixture: ReaderPersistenceTest.Fixture, input: File, documentInfo: DocumentInfo): String {
        val bytes = input.readBytes()
        val source = bytes.toString(Charsets.UTF_8)
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
        val uri = Uri.fromFile(input)
        val opener: suspend (CopySettings?, CancellationSignal) -> PreparedDocument = { _, signal ->
            signal.throwIfCanceled()
            // Every open owns a fresh session, including after the preceding model was closed.
            val session = object : DocumentSession {
                override val info: DocumentInfo = documentInfo
                override fun markdown(signal: CancellationSignal): MarkdownDocument? {
                    signal.throwIfCanceled()
                    return if (documentInfo.continuous) MarkdownDocument.parse(source) else null
                }
                override fun text(signal: CancellationSignal) = source.also { signal.throwIfCanceled() }
                override fun json(signal: CancellationSignal) = "{}".also { signal.throwIfCanceled() }
                override fun renderCover(index: Int, width: Int, height: Int, signal: CancellationSignal): Bitmap {
                    check(Looper.myLooper() != Looper.getMainLooper())
                    signal.throwIfCanceled()
                    return Bitmap.createBitmap(width, minOf(height, 64), Bitmap.Config.ARGB_8888)
                }
                override fun renderPage(index: Int, width: Int, settings: ThemeSettings,
                    signal: CancellationSignal): Bitmap = error("A zero-width state fixture must not render pages")
                override fun close() = Unit
            }
            PreparedDocument(hash, bytes.size.toLong(), input.name, documentInfo.mimeType, session, uri, null)
        }
        fixture.act { reader ->
            ReaderModel::class.java.declaredMethods.single { it.name == "openDocument" }
                .apply { isAccessible = true }.invoke(reader, uri, null, opener)
        }
        return hash
    }
}
