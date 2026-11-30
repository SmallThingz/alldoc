package app.smallthingz.alldoc.sources

import android.content.ContextWrapper
import android.os.Bundle
import android.os.SystemClock
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.core.DocumentFormats
import app.smallthingz.alldoc.engine.DocumentEngine
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BundledExamplesTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun shippedExamplesCoverEveryNamedFormatAndMatchTheirManifest() {
        val examples = ExampleDocuments.list(context)
        val extensions = DocumentFormats.all.flatMap { it.extensions }
        assertEquals(extensions.groupingBy { it }.eachCount(), examples.groupingBy { it.extension }.eachCount())
        assertEquals(examples.size, examples.map { it.id }.toSet().size)
        assertEquals(examples.size, examples.map { it.name }.toSet().size)
        assertTrue("Bundled examples must remain small", examples.sumOf { it.bytes } <= 4L * 1024 * 1024)
        for (example in examples) {
            assertEquals(example.extension, DocumentFormats.extension(example.name))
            assertEquals("Example MIME must retain its declared format family",
                DocumentFormats.find(example.name)?.id,
                DocumentFormats.find(DocumentFormats.routingName(example.name, example.mime))?.id)
            assertTrue(example.title.isNotBlank())
            assertTrue(example.category.isNotBlank())
            val bytes = context.assets.open(example.asset).use { it.readBytes() }
            assertEquals(example.name, example.bytes, bytes.size.toLong())
            assertEquals(example.name, example.sha256, sha256(bytes))
        }
    }

    @Test(timeout = 600_000) fun everyBundledExampleOpensAsReadablePagesThroughTheRealEngine() {
        OwnedHeadlessGuard.admitIfRequested()
        val failures = ArrayList<String>()
        val dotFormats = HashSet<String>()
        val directory = File(context.cacheDir, "example-matrix-${UUID.randomUUID()}")
        val isolated = object : ContextWrapper(context) { override fun getFilesDir() = directory }
        val examples = ExampleDocuments.list(isolated)
        val selectedExtensions = selectExampleExtensions(
            InstrumentationRegistry.getArguments().getString("alldocExampleExtensions"),
            examples.map { it.extension }.toSet()
        )
        emitExampleReceipt("ALLDOC_EXAMPLE_SELECTION", JSONObject()
            .put("schema", 1)
            .put("extensions", JSONArray(selectedExtensions.toList()))
            .put("selectedCount", selectedExtensions.size).put("catalogCount", examples.size)
            .put("fullCatalogRequested", selectedExtensions.size == examples.size)
            .put("catalogSha256", sha256(context.assets.open("examples/manifest.json").use { it.readBytes() })))
        try { for (example in examples.filter { it.extension in selectedExtensions }) {
            val started = SystemClock.elapsedRealtimeNanos()
            var sourceFile: File? = null
            var sourceBeforeHash: String? = null
            var sourceAfterHash: String? = null
            var openNanos: Long? = null
            var openSucceeded = false
            var renderNanos = 0L
            var renderAttempts = 0
            var renderedPages = 0
            var completed = false
            var failureType: String? = null
            try {
                val signal = CancellationSignal()
                val uri = ExampleDocuments.materialize(isolated, example, signal)
                assertEquals("file", uri.scheme)
                val file = File(requireNotNull(uri.path))
                sourceFile = file
                assertEquals(example.name, file.name)
                sourceBeforeHash = sha256(file.readBytes())
                assertEquals(example.sha256, sourceBeforeHash)
                val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                val openStarted = SystemClock.elapsedRealtimeNanos()
                val opened = try {
                    DocumentEngine.open(context, fd, example.name, example.mime, signal)
                } finally { openNanos = SystemClock.elapsedRealtimeNanos() - openStarted }
                openSucceeded = true
                opened.use { session ->
                    assertEquals(example.name, session.info.title)
                    if (example.extension == "dot") dotFormats += session.info.format.lowercase(Locale.ROOT)
                    val pages = session.pageCount(signal)
                    assertTrue("Invalid page count: $pages", pages in 1..128)
                    assertTrue(session.info.fidelity.isNotBlank())
                    val json = java.io.StringWriter().also { session.writeJson(it, signal) }.toString()
                    assertTrue(JSONObject(json).has("format"))
                    if (session.info.textAvailable) {
                        val text = java.io.StringWriter().also { session.writeText(it, signal) }.toString()
                        if (example.asset.startsWith("examples/diagrams/")) {
                            assertEquals("Diagram source changed", file.readText(Charsets.UTF_8), text)
                        } else {
                            val expectedText = when (example.extension) {
                                "tex" -> listOf("An integral measures the area", "\\int_0^1", "\\sum_{n=1}")
                                else -> listOf("AllDoc")
                            }
                            expectedText.forEach { expected ->
                                assertTrue("${example.name}: authored content missing: $expected",
                                    text.contains(expected, ignoreCase = true))
                            }
                        }
                    } else assertEquals("Only a saved visual preview may omit text", "EMBEDDED_PREVIEW_ONLY", session.info.fidelity)
                    if (example.extension in setOf("md", "markdown")) {
                        assertEquals(1, pages); assertTrue(session.info.continuous)
                    }
                    if (example.extension == "tex") {
                        assertEquals("tex", session.info.format)
                        assertEquals(2, session.markdown(signal)?.diagrams()?.size)
                    }
                    for (page in setOf(0, pages - 1)) {
                        val aspect = session.pageAspect(page, signal)
                        assertTrue("Invalid page aspect: $aspect", aspect.isFinite() && aspect > 0f)
                        renderAttempts++
                        val renderStarted = SystemClock.elapsedRealtimeNanos()
                        val image = try {
                            session.renderPage(page, 192, ThemeSettings(ReadingMode.ORIGINAL), signal)
                        } finally { renderNanos += SystemClock.elapsedRealtimeNanos() - renderStarted }
                        try {
                            assertTrue("Invalid rendered size", image.width in 1..192 && image.height in 1..2400)
                            val pixels = IntArray(image.width * image.height)
                            image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
                            assertTrue("Blank page $page", pixels.any { it != pixels[0] })
                        } finally { image.recycle() }
                        renderedPages++
                    }
                    assertEquals(pages, session.pageCount(signal))
                }
                assertEquals("Opening modified the example", example.sha256, sha256(file.readBytes()))
                assertEquals("Cached example moved", uri, ExampleDocuments.materialize(isolated, example, signal))
                if (example.extension == "dot") {
                    assertEquals("The .dot example must exercise Graphviz", setOf("graphviz"), dotFormats)
                }
                completed = true
            } catch (failure: Exception) {
                failureType = failure.javaClass.simpleName
                failures += "${example.name}: ${failure.javaClass.simpleName}: ${failure.message}"
            } catch (failure: AssertionError) {
                failureType = failure.javaClass.simpleName
                failures += "${example.name}: ${failure.message}"
            } finally {
                sourceFile?.let { file ->
                    try {
                        sourceAfterHash = sha256(file.readBytes())
                        if (sourceAfterHash != example.sha256 || sourceAfterHash != sourceBeforeHash) {
                            failureType = failureType ?: "SourceHashMismatch"
                            failures += "${example.extension}: final source hash mismatch"
                        }
                    } catch (failure: Exception) {
                        failureType = failureType ?: failure.javaClass.simpleName
                        failures += "${example.extension}: final source hash unreadable"
                    }
                }
                emitExampleReceipt("ALLDOC_EXAMPLE_RESULT", JSONObject()
                    .put("schema", 1).put("fixtureId", example.id).put("extension", example.extension)
                    .put("status", if (completed && failureType == null) "success" else "error")
                    .put("errorClass", failureType ?: JSONObject.NULL)
                    .put("expectedSourceSha256", example.sha256)
                    .put("sourceBeforeSha256", sourceBeforeHash ?: JSONObject.NULL)
                    .put("sourceAfterSha256", sourceAfterHash ?: JSONObject.NULL)
                    .put("sourceUnchanged", if (sourceBeforeHash != null && sourceAfterHash != null)
                        sourceBeforeHash == sourceAfterHash else JSONObject.NULL)
                    .put("openNanos", openNanos ?: JSONObject.NULL).put("openSucceeded", openSucceeded)
                    .put("renderNanos", renderNanos).put("renderAttempts", renderAttempts)
                    .put("renderedPages", renderedPages)
                    .put("totalNanos", SystemClock.elapsedRealtimeNanos() - started))
            }
        } } finally { directory.deleteRecursively() }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
        if ("dot" in selectedExtensions) {
            assertEquals("The .dot example must exercise Graphviz", setOf("graphviz"), dotFormats)
        }
    }

    private fun selectExampleExtensions(argument: String?, known: Set<String>): Set<String> {
        if (argument == null) return known
        val requested = argument.split(',')
        require(requested.all { it.isNotEmpty() && it in known }) { "Unknown or empty alldocExampleExtensions entry" }
        require(requested.size == requested.toSet().size) { "Duplicate alldocExampleExtensions entry" }
        return requested.toSet()
    }

    private fun emitExampleReceipt(prefix: String, receipt: JSONObject) {
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("stream", "$prefix $receipt\n")
        })
    }

    @Test fun explicitExampleSelectionRejectsEmptyUnknownAndDuplicateExtensions() {
        val known = setOf("pdf", "docx", "dot")
        assertEquals(known, selectExampleExtensions(null, known))
        assertEquals(setOf("pdf", "dot"), selectExampleExtensions("pdf,dot", known))
        assertEquals(setOf("docx"), selectExampleExtensions("docx", known))
        for (invalid in listOf("", ",", "pdf,", ",pdf", "pdf,,dot", "pdf,pdf", "PDF", " pdf", "pdf, dot", "pdff")) {
            assertThrows(IllegalArgumentException::class.java) { selectExampleExtensions(invalid, known) }
        }
    }

    @Test fun compoundExamplesOpenDespiteImageOrPdfNamesAndRejectBrokenContainers() {
        val examples = ExampleDocuments.list(context)
        val file = File.createTempFile("example-compound-", ".bin", context.cacheDir)
        try {
            for (extension in listOf("doc", "xls", "ppt")) {
                val example = examples.first { it.extension == extension }
                val source = context.assets.open(example.asset).use { it.readBytes() }
                file.writeBytes(source)
                for ((name, mime) in listOf("renamed.jpg" to null, "renamed.pdf" to "application/pdf",
                        "renamed.svg" to "image/svg+xml", "renamed" to null, "renamed.jpg" to "application/msword")) {
                    val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                    DocumentEngine.open(context, fd, name, mime, CancellationSignal()).use { session ->
                        assertEquals(name, session.info.title)
                        assertEquals(extension.uppercase(Locale.ROOT), session.info.format)
                        assertTrue(session.text(CancellationSignal()).contains("AllDoc"))
                        assertEquals(DocumentFormats.mimeType(example.name), session.info.mimeType)
                    }
                    assertFalse("Engine did not close its adopted descriptor", fd.fileDescriptor.valid())
                    assertArrayEquals("Opening changed the source", source, file.readBytes())
                }
            }
            val mail = InstrumentationRegistry.getInstrumentation().context.assets.open("admission/unsupported.msg")
                .use { it.readBytes() }
            assertEquals("22fde591b106677c593b41d3bc5a81d23cad2286d955c1ee27de1b11fea72cc1", sha256(mail))
            for (source in listOf(mail, byteArrayOf(0xd0.toByte(), 0xcf.toByte(), 0x11, 0xe0.toByte(),
                    0xa1.toByte(), 0xb1.toByte(), 0x1a, 0xe1.toByte()))) {
                file.writeBytes(source)
                for ((name, mime) in listOf("broken.jpg" to "image/jpeg", "mail.msg" to "application/vnd.ms-outlook",
                        "renamed.doc" to "application/msword")) {
                    val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                    assertThrows(IOException::class.java) {
                        DocumentEngine.open(context, fd, name, mime, CancellationSignal()).use {
                            fail("A compound signature or unsupported mail container is not a supported document")
                        }
                    }
                    assertFalse("Rejected descriptor stayed open", fd.fileDescriptor.valid())
                    assertArrayEquals(source, file.readBytes())
                }
            }
        } finally { file.delete() }
    }

    @Test fun exampleCopiesAreLazyVerifiedRecoverableAndCancellationSafe() {
        val directory = File(context.cacheDir, "example-storage-${UUID.randomUUID()}")
        val isolated = object : ContextWrapper(context) { override fun getFilesDir() = directory }
        try {
            val example = ExampleDocuments.list(isolated).first { it.extension == "md" }
            assertFalse("Browsing copied examples", directory.exists())
            assertThrows(OperationCanceledException::class.java) {
                ExampleDocuments.materialize(isolated, example, CancellationSignal().apply { cancel() })
            }
            assertFalse("Cancelled open copied an example", directory.exists())
            val original = context.assets.open(example.asset).use { it.readBytes() }
            val uri = ExampleDocuments.materialize(isolated, example, CancellationSignal())
            val file = File(requireNotNull(uri.path))
            assertArrayEquals(original, file.readBytes())
            for (bad in listOf(original.copyOf().apply { this[0] = (this[0].toInt() xor 1).toByte() }, byteArrayOf(1))) {
                file.writeBytes(bad)
                val stale = File(file.parentFile, ".partial-abandoned.tmp").apply { writeText("Interrupted copy") }
                assertEquals(uri, ExampleDocuments.materialize(isolated, example, CancellationSignal()))
                assertArrayEquals("Corrupt cached example survived", original, file.readBytes())
                assertFalse("Abandoned copy survived", stale.exists())
            }
            assertThrows(IllegalArgumentException::class.java) {
                ExampleDocuments.materialize(isolated, example.copy(sha256 = "0".repeat(64)), CancellationSignal())
            }
            assertArrayEquals(original, file.readBytes())
            assertEquals(listOf(file.name), requireNotNull(file.parentFile?.list()).toList())
        } finally { directory.deleteRecursively() }
    }

    @Test fun graphvizExampleKeepsPreviouslyMaterializedWordTemplate() {
        val directory = File(context.cacheDir, "example-dot-migration-${UUID.randomUUID()}")
        val isolated = object : ContextWrapper(context) { override fun getFilesDir() = directory }
        try {
            val legacy = File(directory, "examples/office-guide.dot")
            check(requireNotNull(legacy.parentFile).mkdirs())
            val original = context.assets.open("examples/office/office-guide.dot").use { it.readBytes() }
            legacy.writeBytes(original)
            val example = ExampleDocuments.list(isolated).single { it.extension == "dot" }
            assertEquals("text/vnd.graphviz", example.mime)
            val uri = ExampleDocuments.materialize(isolated, example, CancellationSignal())
            assertArrayEquals(original, legacy.readBytes())
            assertEquals(example.sha256, sha256(File(requireNotNull(uri.path)).readBytes()))
            assertNotEquals(legacy.absolutePath, uri.path)
        } finally { directory.deleteRecursively() }
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }
}
