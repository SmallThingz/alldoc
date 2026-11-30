package app.smallthingz.alldoc.clienttest

import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.api.AllDocClient
import app.smallthingz.alldoc.sources.OwnedHeadlessGuard
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32

/** Real SDK/Binder tests. Ready metadata alone does not prove a lazy diagram raster succeeded. */
@Suppress("DEPRECATION")
@RunWith(AndroidJUnit4::class)
class DiagramApiTest {
    @get:Rule val method = TestName()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val files = ArrayList<File>()
    private var reader: ExecutorService? = null
    private var coordinatorDeadline: Long? = null
    private var captureNonce: String? = null
    private var admitted = false

    @Before fun prepare() {
        OwnedHeadlessGuard.admitIfRequested("app.smallthingz.alldoc.clienttest.DiagramApiTest#" + method.methodName)
        admitted = true
        val arguments = InstrumentationRegistry.getArguments()
        val now = SystemClock.elapsedRealtime()
        val supplied = arguments.getString("alldocDeadlineElapsedMs")?.let {
            requireNotNull(it.toLongOrNull()) { "Invalid supplied diagram test deadline" }
        }
        coordinatorDeadline = supplied
        check(supplied == null || supplied > now) { "Coordinator diagram test deadline already expired" }
        captureNonce = arguments.getString("alldocDiagramCapture")?.also {
            require(it.matches(Regex("[a-f0-9]{32}"))) { "alldocDiagramCapture must be 32 lowercase hex characters" }
        }
        assertEquals("app.smallthingz.alldoc.clienttest", context.packageName)
        assertNotEquals(context.applicationInfo.uid,
            context.packageManager.getApplicationInfo(AllDocClient.PACKAGE, 0).uid)
        val service = context.packageManager.getServiceInfo(ComponentName(AllDocClient.PACKAGE, AllDocClient.SERVICE), 0)
        assertEquals(AllDocClient.PACKAGE + ":documents", service.processName)
        reader = Executors.newSingleThreadExecutor { work -> Thread(work, "diagram-api-output").apply { isDaemon = true } }
    }

    @After fun cleanup() {
        if (!admitted) return
        try {
            reader?.let { worker ->
                worker.shutdownNow()
                val wait = coordinatorDeadline?.let { (it - SystemClock.elapsedRealtime()).coerceIn(0L, 1_000L) } ?: 1_000L
                assertTrue("Owned output reader did not terminate", worker.awaitTermination(wait, TimeUnit.MILLISECONDS))
            }
        } finally {
            files.forEach { file -> assertTrue("Owned fixture was not removed: ${file.name}", !file.exists() || file.delete()) }
        }
        // Explicit captures remain in their nonce child for the coordinator to pull.
    }

    @Test fun standaloneMermaidExportsRenderedNodesAndExactSourceAcrossUid() =
        standalone(MERMAID + "\n", ".mmd", "text/vnd.mermaid", "mermaid")

    @Test fun standaloneDotExportsRenderedNodesAndExactSourceAcrossUid() =
        standalone(DOT + "\n", ".dot", "text/vnd.graphviz", "graphviz")

    @Test fun markdownMermaidRendersAmongProseAndTablesAcrossUid() = embedded(MERMAID, "mermaid")

    @Test fun markdownDotRendersAmongProseAndTablesAcrossUid() = embedded(DOT, "dot")

    @Test fun mermaidWordSpacingSurvivesServiceRasterizationAcrossUid() = withClient { client ->
        for (spaced in listOf(true, false)) {
            val phase = if (spaced) "spaced" else "unspaced"
            val label = if (spaced) "IIII IIII" else "IIIIIIII"
            val source = "flowchart LR\n  a[\"$label\"]\n" +
                "  style a fill:#ffffff,stroke:#ffffff,color:#000000,font-family:monospace\n" +
                "  %% exact source café 😀 remains available\n"
            withReady(client, fixture(source, ".mmd"), "text/vnd.mermaid") { document, state ->
                assertStandaloneState(state, "mermaid")
                assertSource(document, source, "mermaid")
                val png = read(document, "png")
                assertCompletePng(png)
                capture(png, document.status(), source, phase = phase)
                assertRenderedWordGap(png, spaced)
                assertStandaloneState(document.status(), "mermaid")
            }
        }
    }

    @Test fun malformedDiagramPngFailsWithoutLosingSourceAcrossUid() = withClient { client ->
        val source = "flowchart LR\n  A[\"Unclosed diagram\"\n"
        withReady(client, fixture(source, ".mmd"), "text/vnd.mermaid") { document, state ->
            assertStandaloneState(state, "mermaid")
            val failure = assertThrows(IOException::class.java) { read(document, "png") }
            val reason = failure.message.orEmpty().lowercase(java.util.Locale.ROOT)
            assertTrue("Expected a diagram syntax error, not a missing or failed runtime: $reason",
                listOf("parse", "syntax", "lexical").any(reason::contains))
            assertEquals("ready", document.status().getString("state"))
            assertSource(document, source, "mermaid")
            capture(null, document.status(), source, failure.message)
        }
    }

    @Test fun malformedEmbeddedMermaidRetainsValidDiagramProseTableAndFooterAcrossUid() = withClient { client ->
        val malformed = "flowchart LR\n  A[\"Unclosed diagram\""
        val source = "# Before diagram\n\n| Key | Value |\n| --- | --- |\n| One | Two |\n\n" +
            "```mermaid\n$MERMAID\n```\n\n```mermaid\n$malformed\n```\n\nFooter after the complete diagram.\n"
        val expected = "Before diagram\n\nKey  Value\nOne  Two\n\n$MERMAID\n\n$malformed\n\nFooter after the complete diagram."
        withReady(client, fixture(source, ".md"), "text/markdown") { document, state ->
            assertEquals("md", state.getString("format"))
            val textBefore = read(document, "text")
            val jsonBefore = read(document, "json")
            assertEquals(expected, textBefore.toString(Charsets.UTF_8))
            val blocks = JSONObject(jsonBefore.toString(Charsets.UTF_8)).getJSONArray("sections")
                .getJSONObject(0).getJSONArray("blocks")
            val code = (0 until blocks.length()).map { blocks.getJSONObject(it) }.filter { it.getString("kind") == "code" }
            assertEquals(listOf(MERMAID, malformed), code.map { it.getString("text") })
            for (block in code) assertEquals(expected.indexOf(block.getString("text")), block.getInt("start"))
            assertGraphPng(read(document, "png"), document.status(), source, embedded = true)
            assertEquals("ready", document.status().getString("state"))
            assertArrayEquals(textBefore, read(document, "text"))
            assertArrayEquals(jsonBefore, read(document, "json"))
        }
    }

    @Test fun cancelledOpeningReleasesInputAndAllowsDiagramReopenAcrossUid() = withClient { client ->
        val pipe = ParcelFileDescriptor.createReliablePipe()
        val inputDescriptor = pipe[0].fileDescriptor
        val readyCallback = AtomicBoolean()
        try {
            // Keep our writer open without bytes: opening cannot finish before cancellation.
            client.open(pipe[0], "cancelled.mmd", "text/vnd.mermaid", onState = { _, value ->
                if (value.getString("state") == "ready") readyCallback.set(true)
            }).use { document ->
                assertEquals("opening", document.status().getString("state"))
                document.close()
                assertEquals("closed", document.status().getString("state"))
                assertFalse("SDK cancellation retained its source descriptor", inputDescriptor.valid())
            }
        } finally { pipe.forEach { it.close() } }
        withReady(client, fixture(MERMAID, ".mmd"), "text/vnd.mermaid") { document, state ->
            assertStandaloneState(state, "mermaid")
            assertSource(document, MERMAID, "mermaid")
            assertGraphPng(read(document, "png"), document.status(), MERMAID)
            assertFalse("A closed opening delivered a ready callback", readyCallback.get())
        }
    }

    @Test fun closingDiagramResultAllowsSubsequentPngAcrossUid() = withClient { client ->
        withReady(client, fixture(DOT, ".gv"), "text/vnd.graphviz") { document, state ->
            assertStandaloneState(state, "graphviz")
            val cancelled = document.read("png", width = WIDTH, theme = "original", imageTreatment = "keep")
            val descriptor = cancelled.descriptor.fileDescriptor
            cancelled.close(); cancelled.close()
            assertFalse("Result.close retained its output descriptor", descriptor.valid())
            assertEquals("ready", document.status().getString("state"))
            assertSource(document, DOT, "graphviz")
            assertGraphPng(read(document, "png"), document.status(), DOT)
            // Lifetime/recovery only: the tiny first render may have finished before close.
        }
    }

    private fun standalone(source: String, suffix: String, mime: String, format: String) = withClient { client ->
        withReady(client, fixture(source, suffix), mime) { document, state ->
            assertStandaloneState(state, format)
            assertSource(document, source, format)
            assertGraphPng(read(document, "png"), document.status(), source)
            assertStandaloneState(document.status(), format)
        }
    }

    private fun embedded(diagram: String, language: String) = withClient { client ->
        val source = "# Before diagram\n\n| Key | Value |\n| --- | --- |\n| One | Two |\n\n" +
            "```$language\n$diagram\n```\n\nFooter after the complete diagram.\n"
        val expected = "Before diagram\n\nKey  Value\nOne  Two\n\n$diagram\n\nFooter after the complete diagram."
        withReady(client, fixture(source, ".md"), "text/markdown") { document, state ->
            assertEquals("md", state.getString("format"))
            assertEquals("SEMANTIC_LAYOUT", state.getString("fidelity"))
            assertEquals("SEMANTIC_LAYOUT", state.getString("textFidelity"))
            assertTrue(state.getBoolean("continuous")); assertTrue(state.getBoolean("reflowable"))
            assertEquals(1, state.getInt("pageCount"))
            assertEquals(expected, read(document, "text").toString(Charsets.UTF_8))
            val json = JSONObject(read(document, "json").toString(Charsets.UTF_8))
            assertEquals("md", json.getString("format")); assertFalse(json.getBoolean("truncated"))
            assertTrue(json.getBoolean("continuous"))
            val blocks = json.getJSONArray("sections").getJSONObject(0).getJSONArray("blocks")
            val code = (0 until blocks.length()).map { blocks.getJSONObject(it) }.single { it.getString("kind") == "code" }
            assertEquals(language, code.getString("language")); assertEquals(diagram, code.getString("text"))
            assertEquals(expected.indexOf(diagram), code.getInt("start"))
            assertGraphPng(read(document, "png"), document.status(), source, embedded = true)
        }
    }

    private fun withClient(block: (AllDocClient) -> Unit) {
        val connected = CountDownLatch(1)
        AllDocClient.connect(context, Executor { it.run() }, onConnected = { connected.countDown() }).use { client ->
            await(connected, "Public AllDoc client did not connect", 10_000L)
            val capabilities = client.capabilities { remainingMillis() }
            assertEquals(AllDocClient.VERSION, capabilities.getInt("protocolVersion"))
            val formats = checkNotNull(capabilities.getParcelableArrayList<Bundle>("formats"))
            for ((id, extensions, mime) in listOf(
                Triple("mermaid", setOf("mmd", "mermaid"), "text/vnd.mermaid"),
                Triple("graphviz", setOf("dot", "gv"), "text/vnd.graphviz"))) {
                val format = formats.single { it.getString("id") == id }
                assertEquals(extensions, checkNotNull(format.getStringArrayList("extensions")).toSet())
                assertTrue(checkNotNull(format.getStringArrayList("mimeTypes")).contains(mime))
                assertEquals(listOf("text", "json", "pagePng"), format.getStringArrayList("outputs"))
            }
            block(client)
        }
    }

    private fun withReady(client: AllDocClient, source: File, mime: String,
        block: (AllDocClient.Document, Bundle) -> Unit) {
        val settled = CountDownLatch(1)
        val callbackOwner = AtomicReference<AllDocClient.Document>()
        val callbackState = AtomicReference<Bundle>()
        val input = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)
        val inputDescriptor = input.fileDescriptor
        client.openForPreview(input, source.name, mime, checkOpen = { remainingMillis() }, onState = { owner, value ->
            if (value.getString("state") != "opening") {
                callbackOwner.set(owner); callbackState.set(Bundle(value)); settled.countDown()
            }
        }).use { document ->
            await(settled, "Diagram did not settle")
            assertSame("Callback must carry the usable SDK owner", document, callbackOwner.get())
            val state = checkNotNull(callbackState.get())
            assertEquals(state.getString("error"), "ready", state.getString("state"))
            assertEquals("ready", document.status().getString("state"))
            assertFalse("Settled opening retained its provider input", inputDescriptor.valid())
            block(document, state)
        }
    }

    private fun fixture(source: String, suffix: String): File =
        File.createTempFile("diagram-api-", suffix, context.cacheDir).also { files += it; it.writeText(source) }

    private fun assertStandaloneState(state: Bundle, format: String) {
        assertEquals("ready", state.getString("state")); assertEquals(format, state.getString("format"))
        assertEquals("DIAGRAM", state.getString("fidelity")); assertEquals("SOURCE_TEXT", state.getString("textFidelity"))
        assertEquals(1, state.getInt("pageCount")); assertTrue(state.getBoolean("paginationKnown"))
        assertEquals("page", state.getString("view")); assertTrue(state.getBoolean("textAvailable"))
        assertFalse(state.getBoolean("continuous")); assertFalse(state.getBoolean("reflowable"))
    }

    private fun assertSource(document: AllDocClient.Document, source: String, format: String) {
        assertArrayEquals(source.toByteArray(Charsets.UTF_8), read(document, "text"))
        val json = JSONObject(read(document, "json").toString(Charsets.UTF_8))
        assertEquals(format, json.getString("format")); assertEquals("SOURCE_TEXT", json.getString("fidelity"))
        assertFalse(json.getBoolean("truncated"))
        val sections = json.getJSONArray("sections")
        assertEquals(1, sections.length())
        val blocks = sections.getJSONObject(0).getJSONArray("blocks")
        assertEquals(1, blocks.length()); assertEquals("code", blocks.getJSONObject(0).getString("kind"))
        assertEquals(source, blocks.getJSONObject(0).getString("text"))
    }

    private fun read(document: AllDocClient.Document, format: String): ByteArray {
        remainingMillis()
        document.read(format, width = WIDTH, theme = "original", imageTreatment = "keep").use { result ->
            val work = checkNotNull(reader).submit<ByteArray> { result.inputStream().use { boundedBytes(it) } }
            try { return work.get(remainingMillis(), TimeUnit.MILLISECONDS) }
            catch (failure: ExecutionException) { throw failure.cause ?: failure }
            catch (failure: TimeoutException) { throw AssertionError("$format output exceeded its bounded wait", failure) }
            finally {
                // Closing the descriptor unblocks a reader even when InputStream ignores interruption.
                try { result.close() } finally { work.cancel(true) }
            }
        }
    }

    private fun boundedBytes(input: InputStream): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            remainingMillis()
            val count = input.read(buffer)
            if (count < 0) return output.toByteArray() // reliable-pipe errors must surface at this EOF
            if (output.size().toLong() + count > MAX_OUTPUT) throw IOException("Diagram output exceeds the public 32 MiB limit")
            output.write(buffer, 0, count)
        }
    }

    private fun assertGraphPng(bytes: ByteArray, state: Bundle, source: String, embedded: Boolean = false) {
        assertCompletePng(bytes)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        assertEquals(WIDTH, bounds.outWidth)
        assertTrue("Invalid complete image height", bounds.outHeight in 1..8192)
        assertTrue(bounds.outWidth.toLong() * bounds.outHeight <= 8_000_000L)
        capture(bytes, state, source)
        val image = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        try {
            val red = region(image) { r, g, b -> r > 200 && g < 80 && b < 80 }
            val blue = region(image) { r, g, b -> b > 200 && r < 80 && g < 100 }
            for (area in listOf(red, blue)) {
                assertTrue("Authored node fill is missing; source text is not a rendered diagram", area.count > 200)
                assertTrue("Authored node dimensions are missing", area.right - area.left > 20 && area.bottom - area.top > 20)
                assertTrue("Node label ink is missing", ink(image, area.left + 4, area.top + 4, area.right - 3, area.bottom - 3) > 20)
            }
            assertTrue("LR nodes overlap or appear in the wrong order", red.right < blue.left && red.centerX < blue.centerX)
            assertTrue("Diagram connector is missing", ink(image, red.right + 2, minOf(red.top, blue.top),
                blue.left - 1, maxOf(red.bottom, blue.bottom) + 1) > 10)
            if (embedded) {
                val before = minOf(red.top, blue.top) - 8
                assertTrue("Heading/table before diagram are missing", ink(image, 20, 15, image.width - 20, before) > 100)
                var lines = 0; var lastInkRow = -10
                for (y in 15 until before) if (ink(image, 20, y, image.width - 20, y + 1) > 8) {
                    if (y - lastInkRow > 3) lines++
                    lastInkRow = y
                }
                assertTrue("Expected heading and both table rows above the diagram", lines >= 3)
                assertTrue("Footer after complete diagram is missing", ink(image, 20,
                    maxOf(red.bottom, blue.bottom) + 8, image.width - 20, image.height - 15) > 50)
            }
        } finally { image.recycle() }
    }

    private fun assertCompletePng(bytes: ByteArray) {
        assertTrue("Expected a PNG signature", bytes.size >= 8 && bytes.copyOf(8).contentEquals(
            byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)))
        fun uint(offset: Int): Long = (0..3).fold(0L) { value, index ->
            (value shl 8) or (bytes[offset + index].toLong() and 255)
        }
        var offset = 8; var sawData = false
        while (offset < bytes.size) {
            remainingMillis()
            assertTrue("Truncated PNG chunk header", bytes.size - offset >= 12)
            val length = uint(offset)
            assertTrue("Truncated PNG chunk payload", length <= bytes.size.toLong() - offset - 12)
            val count = length.toInt()
            val type = String(bytes, offset + 4, 4, Charsets.US_ASCII)
            if (offset == 8) { assertEquals("IHDR", type); assertEquals(13, count) }
            val crc = CRC32().apply { update(bytes, offset + 4, count + 4) }
            assertEquals("PNG $type checksum", uint(offset + 8 + count), crc.value)
            offset += count + 12
            if (type == "IDAT") sawData = true
            if (type == "IEND") {
                assertEquals(0, count); assertTrue("PNG has no image data", sawData)
                assertEquals("Unexpected bytes after PNG IEND", bytes.size, offset)
                return
            }
        }
        fail("PNG ended before IEND")
    }

    /** Actual glyph pixels: a source/SVG string assertion would miss AndroidSVG trimming each word. */
    private fun assertRenderedWordGap(bytes: ByteArray, spaced: Boolean) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        assertEquals(WIDTH, bounds.outWidth)
        assertTrue("Invalid complete image height", bounds.outHeight in 1..8192)
        assertTrue(bounds.outWidth.toLong() * bounds.outHeight <= 8_000_000L)
        val image = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        try {
            // White fill/stroke leaves only eight black I glyphs; no box/arrow can fake the gap.
            val columns = BooleanArray(image.width)
            val row = IntArray(image.width)
            for (y in 0 until image.height) {
                remainingMillis(); image.getPixels(row, 0, image.width, 0, y, image.width, 1)
                for (x in row.indices) {
                    val pixel = row[x]
                    if (((pixel ushr 16) and 255) < 80 && ((pixel ushr 8) and 255) < 80 && (pixel and 255) < 80)
                        columns[x] = true
                }
            }
            val glyphs = ArrayList<IntRange>()
            var start = -1
            for (x in 0..columns.size) {
                if (x < columns.size && columns[x]) {
                    if (start < 0) start = x
                } else if (start >= 0) {
                    glyphs += start until x
                    start = -1
                }
            }
            assertEquals("Expected eight rendered I glyphs, not a blank or source-only image", 8, glyphs.size)
            val gaps = glyphs.zipWithNext { left, right -> right.first - left.last - 1 }
            val ordinary = gaps.filterIndexed { index, _ -> index != 3 }.sorted()
            val median = (ordinary[2] + ordinary[3]) / 2.0
            val middle = gaps[3]
            if (spaced) {
                assertTrue("Authored word space disappeared from PNG: glyph gaps=$gaps",
                    middle >= median * 1.5 + 2.0)
            } else {
                assertTrue("Unspaced label unexpectedly gained a word gap: glyph gaps=$gaps",
                    gaps.max() - gaps.min() <= 2)
            }
        } finally { image.recycle() }
    }

    private data class Region(var count: Int = 0, var left: Int = Int.MAX_VALUE, var top: Int = Int.MAX_VALUE,
        var right: Int = -1, var bottom: Int = -1, var sumX: Long = 0) {
        val centerX: Double get() = sumX.toDouble() / count.coerceAtLeast(1)
    }
    private fun region(image: Bitmap, matches: (Int, Int, Int) -> Boolean): Region {
        val result = Region(); val row = IntArray(image.width)
        for (y in 0 until image.height) {
            remainingMillis(); image.getPixels(row, 0, image.width, 0, y, image.width, 1)
            for (x in row.indices) {
                val pixel = row[x]
                if (matches((pixel ushr 16) and 255, (pixel ushr 8) and 255, pixel and 255)) {
                    result.count++; result.sumX += x
                    result.left = minOf(result.left, x); result.right = maxOf(result.right, x)
                    result.top = minOf(result.top, y); result.bottom = maxOf(result.bottom, y)
                }
            }
        }
        return result
    }
    private fun ink(image: Bitmap, left: Int, top: Int, right: Int, bottom: Int): Int {
        if (left >= right || top >= bottom) return 0
        var count = 0
        for (y in top.coerceAtLeast(0) until bottom.coerceAtMost(image.height)) {
            remainingMillis()
            for (x in left.coerceAtLeast(0) until right.coerceAtMost(image.width)) {
                val pixel = image.getPixel(x, y)
                if (((pixel ushr 16) and 255) < 100 && ((pixel ushr 8) and 255) < 100 && (pixel and 255) < 100) count++
            }
        }
        return count
    }

    /** Optional capture only. Fresh nonce owner marker, create-only filenames, no default artifacts. */
    private fun capture(png: ByteArray?, state: Bundle, source: String, expectedError: String? = null, phase: String? = null) {
        val nonce = captureNonce ?: return
        remainingMillis()
        val methodName = method.methodName.also { require(it.matches(Regex("[A-Za-z0-9_]+"))) }
        val filename = methodName + (phase?.also { require(it.matches(Regex("[a-z0-9-]+"))) }?.let { "-$it" } ?: "")
        val directory = File(context.cacheDir, "diagram-capture-$nonce")
        val owner = context.packageName + "\n" + nonce + "\n"
        val marker = File(directory, "owner.txt")
        if (directory.mkdir()) {
            check(marker.createNewFile()); marker.writeText(owner)
        } else {
            check(directory.isDirectory && directory.canonicalFile == File(context.cacheDir.canonicalFile, directory.name) &&
                marker.isFile && marker.length() <= 128 && marker.readText() == owner) { "Capture child is not owned by this nonce" }
        }
        val dimensions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val image = png?.let { bytes ->
            require(bytes.size.toLong() <= MAX_OUTPUT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, dimensions)
            File(directory, "$filename-service.png").also {
                check(it.createNewFile()) { "Capture filename already exists" }
                it.outputStream().use { output -> output.write(bytes) }
            }
        }
        val hash = png?.let(::sha256)
        val provenance = if (png == null) "service request error" else "service PNG"
        val report = JSONObject().put("version", 1).put("selector", javaClass.name + "#" + methodName)
            .put("captureOnly", true).put("provenance", provenance)
            .put("phase", phase ?: JSONObject.NULL)
            .put("sourceSha256", sha256(source.toByteArray(Charsets.UTF_8)))
            .put("state", state.getString("state")).put("format", state.getString("format"))
            .put("fidelity", state.getString("fidelity")).put("textFidelity", state.getString("textFidelity"))
            .put("pageCount", state.getInt("pageCount")).put("continuous", state.getBoolean("continuous"))
            .put("warnings", JSONArray(state.getStringArrayList("warnings").orEmpty()))
            .put("bytes", png?.size ?: 0).put("sha256", hash ?: JSONObject.NULL)
            .put("width", if (png == null) 0 else dimensions.outWidth)
            .put("height", if (png == null) 0 else dimensions.outHeight)
            .put("expectedPngError", expectedError?.take(240) ?: JSONObject.NULL)
        val metadata = File(directory, "$filename-status.json")
        check(metadata.createNewFile()) { "Capture status filename already exists" }
        metadata.writeText(report.toString())
        instrumentation.sendStatus(2, Bundle().apply {
            putString("statusPath", metadata.absolutePath); putString("provenance", provenance)
            image?.let { putString("path", it.absolutePath) }
            hash?.let { putString("sha256", it) }
            putLong("bytes", png?.size?.toLong() ?: 0L)
            putInt("width", if (png == null) 0 else dimensions.outWidth)
            putInt("height", if (png == null) 0 else dimensions.outHeight)
            putString("stream", "[diagram-api-capture] ${metadata.absolutePath}\n")
        })
    }
    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun await(latch: CountDownLatch, message: String, limit: Long = 20_000L) =
        assertTrue(message, latch.await(remainingMillis(limit), TimeUnit.MILLISECONDS))
    /** Bound each correctness wait; a whole-case deadline exists only when the coordinator supplies it. */
    private fun remainingMillis(limit: Long = 20_000L): Long {
        val remaining = coordinatorDeadline?.minus(SystemClock.elapsedRealtime()) ?: return limit
        if (remaining <= 0) throw AssertionError("Coordinator diagram test deadline expired")
        return minOf(limit, remaining)
    }

    private companion object {
        const val WIDTH = 640
        const val MAX_OUTPUT = 32L * 1024 * 1024
        val MERMAID = """
            flowchart LR
              %% source café 😀 remains exact
              A["Start"] --> B["Finish"]
              style A fill:#ff0000,stroke:#202020,color:#000000
              style B fill:#0000ff,stroke:#202020,color:#000000
        """.trimIndent()
        val DOT = """
            digraph Diagram {
              // source café 😀 remains exact
              rankdir=LR;
              node [shape=box, style=filled, color="#202020", fontcolor="#000000"];
              A [label="Start", fillcolor="#ff0000"];
              B [label="Finish", fillcolor="#0000ff"];
              A -> B [color="#202020"];
            }
        """.trimIndent()
    }
}
