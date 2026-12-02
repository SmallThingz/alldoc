package app.smallthingz.alldoc.render

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Color
import android.graphics.Rect
import android.os.CancellationSignal
import android.os.OperationCanceledException
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.BuildConfig
import app.smallthingz.alldoc.engine.WorksheetRequestTiming
import app.smallthingz.alldoc.engine.SheetCellRange
import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetRenderAdmission
import app.smallthingz.alldoc.engine.SheetRenderSuperseded
import app.smallthingz.alldoc.engine.WorksheetPatchPixels
import app.smallthingz.alldoc.engine.SheetViewport
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(AndroidJUnit4::class)
class WorkbookWireTest {
    private fun sheet(index: Int = 3) = JSONObject().put("index", index).put("name", "Sheet $index")
        .put("rowCount", 4).put("columnCount", 2).put("usedRows", 3).put("usedColumns", 2)
        .put("width", 100.0).put("height", 30.0).put("showGridlines", true).put("showHeadings", true)
        .put("rightToLeft", false).put("freezeRows", 0).put("freezeColumns", 0)
    private fun header(kind: Int, json: Int, png: Int = 0, id: Int = 1) =
        ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
            .put("ZSG1".toByteArray()).putInt(kind).putInt(id).putInt(json).putInt(png).array()
    private fun rejects(action: () -> Unit) {
        try { action(); fail("Invalid worksheet receipt accepted") } catch (_: Exception) { }
    }

    private fun rawFrame(viewport: SheetViewport, bytes: ByteArray, id: Int = 1): WorkbookWire.Frame =
        WorkbookWire.Frame(3, id, JSONObject().put("sheet", viewport.sheet).put("x", viewport.x).put("y", viewport.y)
            .put("scale", viewport.scale).put("width", viewport.width).put("height", viewport.height)
            .put("rasterEncoding", WorkbookWire.RAW_ENCODING).put("rowBytes", viewport.width * 4), bytes)

    private fun framed(frame: WorkbookWire.Frame): ByteArray {
        val json = frame.json.toString().toByteArray()
        return header(frame.kind, json.size, frame.png.size, frame.id) + json + frame.png
    }

    /** Only the OS child is scripted: Worker/startup, request gates, wire, slot and cleanup are production code. */
    private class ScriptedWorkbookChild(startup: ByteArray, replies: List<ByteArray>) : Process() {
        @Volatile private var alive = true
        var waited = false
        var scratch: File? = null
        var stdinClosed = false
        var stdoutClosed = false
        var stderrClosed = false
        val commands = mutableListOf<JSONObject>()
        var onCommand: (JSONObject) -> Unit = {}
        private val output = object : ByteArrayOutputStream() {
            override fun flush() {
                check(size() <= 1024 && commands.size < 8)
                val command = JSONObject(toString("UTF-8").trimEnd())
                reset()
                commands.add(command)
                onCommand(command)
            }
            override fun close() { stdinClosed = true; super.close() }
        }
        private val input = object : ByteArrayInputStream(startup + replies.fold(byteArrayOf()) { a, b -> a + b }) {
            override fun close() { stdoutClosed = true; super.close() }
        }
        private val errors = object : ByteArrayInputStream(byteArrayOf()) {
            override fun close() { stderrClosed = true; super.close() }
        }
        override fun getOutputStream(): OutputStream = output
        override fun getInputStream(): InputStream = input
        override fun getErrorStream(): InputStream = errors
        override fun isAlive(): Boolean = alive
        override fun destroy() { alive = false }
        override fun destroyForcibly(): Process { destroy(); return this }
        override fun waitFor(): Int { check(!alive); waited = true; return 0 }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = !alive
        override fun exitValue(): Int { if (alive) throw IllegalThreadStateException(); return 0 }
    }

    private fun workerStartup(raw: Boolean): ByteArray {
        val info = JSONObject().put("version", 1).put("activeSheet", 3)
            .put("sheets", JSONArray().put(sheet())).put("warnings", JSONArray())
        if (raw) info.put("rasterEncodings", JSONArray(listOf("png", WorkbookWire.RAW_ENCODING)))
        return framed(WorkbookWire.Frame(1, 0, info, byteArrayOf()))
    }

    private fun opaqueReply(viewport: SheetViewport, raw: Boolean): ByteArray {
        val bytes = if (raw) ByteArray(viewport.width * viewport.height * 4) {
            if (it % 4 == 0 || it % 4 == 3) (-1).toByte() else 0
        } else {
            val image = Bitmap.createBitmap(viewport.width, viewport.height, Bitmap.Config.ARGB_8888)
            try {
                image.eraseColor(Color.RED)
                ByteArrayOutputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)); it.toByteArray() }
            } finally { image.recycle() }
        }
        val frame = rawFrame(viewport, bytes)
        if (!raw) { frame.json.put("rasterEncoding", "png"); frame.json.remove("rowBytes") }
        return framed(frame)
    }

    private fun withScriptedWorkbook(children: List<ScriptedWorkbookChild>,
        allocate: (Int, Int) -> Bitmap = { width, height -> Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888) },
        block: (WorkbookProcess) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File.createTempFile("worksheet-request-", "", context.cacheDir).apply { check(delete()); check(mkdir()) }
        val input = File(directory, "input.xlsx").apply { writeBytes(byteArrayOf(1)) }
        val launcher = File(context.applicationInfo.nativeLibraryDir, "liballrun.so")
        val module = RenderProcess.Module(launcher, launcher, directory)
        var launched = 0
        try {
            assertTrue(module.available())
            WorkbookProcess(module, input, launch = { builder ->
                check(launched < children.size) { "Unexpected replacement or duplicate render worker" }
                children[launched++].also { it.scratch = requireNotNull(builder.directory()) }
            }, allocateRaster = allocate).use(block)
            assertEquals(children.size, launched)
            for (child in children) {
                assertFalse(child.isAlive); assertTrue(child.waited)
                assertTrue(child.stdinClosed && child.stdoutClosed && child.stderrClosed)
                assertFalse(requireNotNull(child.scratch).exists())
            }
            assertEquals(1, RenderProcess.SLOT.availablePermits())
            assertArrayEquals(byteArrayOf(1), input.readBytes())
        } finally {
            // Assertion failures still retire only these test-owned scripted children/files.
            children.forEach { it.destroy() }
            directory.deleteRecursively()
        }
    }

    @Test fun replacementWorkersRenegotiateRawWithoutReusingCachedWorkbookCapability() {
        val viewport = SheetViewport(3, 0.0, 0.0, 1.0, 3, 2)
        val modes = listOf(true to true, true to false, false to false, true to true)
        val children = modes.map { (capability, replyRaw) ->
            ScriptedWorkbookChild(workerStartup(capability), listOf(opaqueReply(viewport, replyRaw)))
        }
        var allocations = 0
        val observe = BuildConfig.DEBUG && BuildConfig.READER_TIMING
        val timing = WorksheetRequestTiming(observe)
        withScriptedWorkbook(children, allocate = { width, height ->
            allocations++; Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        }) { process ->
            for ((index, mode) in modes.withIndex()) {
                val raw = mode.first
                val token = timing.reserve(false)
                val image = requireNotNull(WorksheetRequestTiming.capture(token) {
                    process.render(viewport, CancellationSignal(), null)
                })
                try { assertEquals(Color.RED, image.bitmap.getPixel(1, 1)) } finally { image.bitmap.recycle() }
                token?.finish(WorksheetRequestTiming.Outcome.COMPLETE)
                val command = children[index].commands.single()
                assertEquals(1, command.getInt("id"))
                assertEquals(raw, command.has("rasterEncoding"))
                if (raw) assertEquals(WorkbookWire.RAW_ENCODING, command.getString("rasterEncoding"))
                process.pause()
                assertFalse(children[index].isAlive); assertTrue(children[index].waited)
                assertEquals(1, RenderProcess.SLOT.availablePermits())
            }
        }
        assertEquals(3, allocations)
        if (observe) {
            assertFalse(timing.snapshot().failed)
            assertEquals(listOf(WorksheetRequestTiming.RasterEncoding.RGBA_OPAQUE, WorksheetRequestTiming.RasterEncoding.PNG,
                WorksheetRequestTiming.RasterEncoding.PNG, WorksheetRequestTiming.RasterEncoding.RGBA_OPAQUE),
                timing.snapshot().records.map { it.rasterEncoding })
        }
    }

    @Test fun admissionChangingDuringRawPreparationSkipsWriteAndCancellationWins() {
        val viewport = SheetViewport(3, 0.0, 0.0, 1.0, 3, 2)
        for (cancel in listOf(false, true)) {
            val child = ScriptedWorkbookChild(workerStartup(true), if (cancel) emptyList() else listOf(opaqueReply(viewport, true)))
            val signal = CancellationSignal()
            var obsolete = false
            var prepared = 0
            val images = mutableListOf<Bitmap>()
            val admission = SheetRenderAdmission<String>(emptySet()) { obsolete }
            withScriptedWorkbook(listOf(child), allocate = { width, height ->
                Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
                    images.add(it)
                    if (++prepared == 1) { obsolete = true; if (cancel) signal.cancel() }
                }
            }) { process ->
                if (cancel) assertThrows(OperationCanceledException::class.java) { process.render(viewport, signal, admission) }
                else assertNull(process.render(viewport, signal, admission))
                assertTrue(child.commands.isEmpty())
                assertTrue(images.single().isRecycled)
                assertEquals(1, RenderProcess.SLOT.availablePermits())
                if (cancel) { assertFalse(child.isAlive); assertTrue(child.waited) }
                else {
                    assertTrue(child.isAlive) // Drained startup remains useful; no worker restart.
                    obsolete = false
                    val result = requireNotNull(process.render(viewport, signal, admission))
                    try { assertEquals(Color.RED, result.bitmap.getPixel(1, 1)) } finally { result.bitmap.recycle() }
                    assertEquals(1, child.commands.single().getInt("id"))
                }
            }
        }
    }

    @Test fun unsupportedActualBitmapLayoutUsesPngOnItsFirstAndOnlyExchange() {
        val viewport = SheetViewport(3, 0.0, 0.0, 1.0, 3, 2)
        val child = ScriptedWorkbookChild(workerStartup(true), listOf(opaqueReply(viewport, false)))
        val rejected = mutableListOf<Bitmap>()
        child.onCommand = {
            assertFalse(it.has("rasterEncoding"))
            assertTrue("Rejected target must retire before command write", rejected.single().isRecycled)
        }
        withScriptedWorkbook(listOf(child), allocate = { width, height ->
            Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565).also(rejected::add)
        }) { process ->
            val image = requireNotNull(process.render(viewport, CancellationSignal(), null))
            try { assertEquals(Color.RED, image.bitmap.getPixel(1, 1)); assertFalse(image.bitmap.isRecycled) }
            finally { image.bitmap.recycle() }
            assertEquals(1, child.commands.size)
            assertEquals(1, child.commands.single().getInt("id"))
            assertEquals(1, RenderProcess.SLOT.availablePermits())
        }
        assertEquals(1, rejected.size)
    }

    @Test fun allocationAndExchangeFailuresRetireOwnedTargetChildAndPermitBeforeRecovery() {
        val viewport = SheetViewport(3, 0.0, 0.0, 1.0, 3, 2)
        for (allocationFails in listOf(true, false)) {
            val broken = ScriptedWorkbookChild(workerStartup(true), emptyList())
            val replacement = ScriptedWorkbookChild(workerStartup(false), listOf(opaqueReply(viewport, false)))
            val allocationFailure = OutOfMemoryError("Owned raw-target allocation fixture")
            val allocated = mutableListOf<Bitmap>()
            var attempts = 0
            withScriptedWorkbook(listOf(broken, replacement), allocate = { width, height ->
                attempts++
                if (allocationFails) throw allocationFailure
                Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also(allocated::add)
            }) { process ->
                if (allocationFails) assertSame(allocationFailure, assertThrows(OutOfMemoryError::class.java) {
                    process.render(viewport, CancellationSignal(), null)
                }) else {
                    val failure = assertThrows(IOException::class.java) { process.render(viewport, CancellationSignal(), null) }
                    assertTrue(failure.cause is EOFException)
                    assertTrue(allocated.single().isRecycled)
                }
                assertFalse(broken.isAlive); assertTrue(broken.waited)
                assertTrue(broken.stdinClosed && broken.stdoutClosed && broken.stderrClosed)
                assertFalse(requireNotNull(broken.scratch).exists())
                assertEquals(if (allocationFails) 0 else 1, broken.commands.size)
                assertEquals(1, attempts)
                assertEquals(1, RenderProcess.SLOT.availablePermits())
                val image = requireNotNull(process.render(viewport, CancellationSignal(), null))
                try { assertEquals(Color.RED, image.bitmap.getPixel(1, 1)) } finally { image.bitmap.recycle() }
                assertEquals(1, replacement.commands.single().getInt("id"))
                assertFalse(replacement.commands.single().has("rasterEncoding"))
                assertEquals("Legacy replacement must not try raw allocation", 1, attempts)
            }
        }
    }

    /** A byte-for-byte tap around a real packaged child; never supplies or edits protocol bytes. */
    private class ObservedPackagedWorkbookChild(val actual: Process, val scratch: File) : Process() {
        private val received = ByteArrayOutputStream()
        private val sent = ByteArrayOutputStream()
        var waited = false
        var inputClosed = false
        var outputClosed = false
        var errorClosed = false
        private fun append(target: ByteArrayOutputStream, bytes: ByteArray, offset: Int, count: Int, limit: Int) {
            synchronized(target) {
                check(count >= 0 && target.size() <= limit - count) { "Owned native wire capture exceeded its test bound" }
                target.write(bytes, offset, count)
            }
        }
        private val input = object : InputStream() {
            override fun read(): Int = actual.inputStream.read().also { value ->
                if (value >= 0) append(received, byteArrayOf(value.toByte()), 0, 1, 1024 * 1024)
            }
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                actual.inputStream.read(bytes, offset, length).also { count ->
                    if (count > 0) append(received, bytes, offset, count, 1024 * 1024)
                }
            override fun close() { try { actual.inputStream.close() } finally { inputClosed = true } }
        }
        private val output = object : OutputStream() {
            override fun write(value: Int) {
                actual.outputStream.write(value)
                append(sent, byteArrayOf(value.toByte()), 0, 1, 8192)
            }
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                actual.outputStream.write(bytes, offset, length)
                append(sent, bytes, offset, length, 8192)
            }
            override fun flush() = actual.outputStream.flush()
            override fun close() { try { actual.outputStream.close() } finally { outputClosed = true } }
        }
        private val errors = object : java.io.FilterInputStream(actual.errorStream) {
            override fun close() { try { super.close() } finally { errorClosed = true } }
        }
        override fun getInputStream(): InputStream = input
        override fun getOutputStream(): OutputStream = output
        override fun getErrorStream(): InputStream = errors
        override fun isAlive(): Boolean = actual.isAlive
        override fun destroy() = actual.destroy()
        override fun destroyForcibly(): Process { actual.destroyForcibly(); return this }
        override fun waitFor(): Int = actual.waitFor().also { waited = true }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = actual.waitFor(timeout, unit).also {
            if (it) waited = true
        }
        override fun exitValue(): Int = actual.exitValue()
        fun commands(): List<JSONObject> = synchronized(sent) {
            sent.toString("UTF-8").lineSequence().filter { it.isNotEmpty() }.map(::JSONObject).toList()
        }
        fun frames(): List<WorkbookWire.Frame> = synchronized(received) {
            ByteArrayInputStream(received.toByteArray()).use { bytes ->
                buildList { while (bytes.available() > 0) { check(size < 8); add(WorkbookWire.read(bytes)) } }
            }
        }
    }

    private fun nativeEvidenceSha(file: File): String {
        check(file.isFile && file.length() in 1..(128L * 1024 * 1024))
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                check(!Thread.currentThread().isInterrupted) { "Owned native evidence interrupted" }
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Compare every opaque ARGB value, independent of Bitmap alpha/configuration metadata. */
    private fun assertNativeTransportPixels(expected: Bitmap, actual: Bitmap) {
        assertEquals(128, expected.width); assertEquals(64, expected.height)
        assertEquals(128, actual.width); assertEquals(64, actual.height)
        val expectedPixels = IntArray(128 * 64)
        val actualPixels = IntArray(128 * 64)
        expected.getPixels(expectedPixels, 0, 128, 0, 0, 128, 64)
        actual.getPixels(actualPixels, 0, 128, 0, 0, 128, 64)
        assertArrayEquals("Every fractional-boundary and authored-color pixel must match", expectedPixels, actualPixels)
    }

    /** Row-major, top-left origin, explicit A,R,G,B bytes; no PNG or native-endian storage bytes. */
    private fun nativePixelSha(image: Bitmap): String {
        assertEquals(128, image.width); assertEquals(64, image.height)
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val pixels = IntArray(128)
        val bytes = ByteArray(128 * 4)
        for (y in 0 until 64) {
            image.getPixels(pixels, 0, 128, 0, y, 128, 1)
            for ((x, argb) in pixels.withIndex()) {
                assertEquals("Native comparison raster must be opaque", 255, argb ushr 24)
                for (channel in 0 until 4) bytes[x * 4 + channel] = (argb ushr (24 - channel * 8)).toByte()
            }
            digest.update(bytes)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Input catalog identity, not a claim about which faces actually shaped a glyph. */
    private fun nativePlatformFontIdentity(): JSONObject {
        // Same nonrecursive roots, entry/file bounds and canonical-parent filter as office-fonts.
        val roots = listOf("/system/fonts", "/product/fonts", "/system_ext/fonts", "/vendor/fonts").mapNotNull {
            try { File(android.system.Os.realpath(it)) } catch (_: android.system.ErrnoException) { null }
        }
        val files = sortedMapOf<String, File>()
        var examined = 0
        for (root in roots) {
            val entries = try {
                java.nio.file.Files.newDirectoryStream(root.toPath()).use { stream ->
                    stream.asSequence().take(513 - examined).map { it.toFile() }.toList()
                }
            } catch (_: IOException) { continue }
            if (entries.size > 512 - examined) break
            examined += entries.size
            for (entry in entries) {
                val file = try { File(android.system.Os.realpath(entry.path)) }
                    catch (_: android.system.ErrnoException) { continue }
                if (file.parentFile !in roots || file.extension.lowercase(java.util.Locale.ROOT) !in
                    listOf("ttf", "otf", "ttc", "otc")) continue
                if (file.isFile && file.length() in 1..(32L * 1024 * 1024)) files[file.path] = file
            }
            if (examined == 512) break
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        var totalBytes = 0L
        for ((path, file) in files) {
            val size = file.length()
            val sha = nativeEvidenceSha(file)
            check(file.length() == size) { "Platform font length changed during evidence collection" }
            // Length-delimited UTF-8 path, decimal length and lowercase content hash.
            val pathBytes = path.toByteArray(Charsets.UTF_8)
            digest.update("${pathBytes.size}:".toByteArray(Charsets.UTF_8))
            digest.update(pathBytes)
            digest.update(":$size:$sha\n".toByteArray(Charsets.UTF_8))
            totalBytes += size
        }
        return JSONObject().put("schema", 1).put("policy", "office-fonts-system-catalog-v1")
            .put("roots", JSONArray(roots.map { it.path })).put("examinedEntries", examined)
            .put("fileCount", files.size).put("fileBytes", totalBytes)
            .put("catalogSha256", digest.digest().joinToString("") { "%02x".format(it) })
            .put("managedSnapshot", false).put("resolvedFacesObserved", false)
            .put("observedAt", "after-both-workers-retired")
    }

    @Test(timeout = 60_000)
    fun packagedNativeWorkerNegotiatesRawMatchesDefaultPngAndRenegotiatesAfterPause() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val nonce = requireNotNull(InstrumentationRegistry.getArguments().getString("alldocEvidenceNonce"))
        require(nonce.matches(Regex("[a-f0-9]{32}")))
        val directory = File(context.cacheDir, "worksheet-raw-native-$nonce").apply { check(mkdir()) }
        val scratch = File(directory, "scratch").apply { check(mkdir()) }
        val input = File(directory, "selection-border-controls.xlsx")
        val native = File(context.applicationInfo.nativeLibraryDir)
        val module = RenderProcess.Module(File(native, "liballrender.so"), File(native, "liballrun.so"), scratch, packaged = true)
        val report = JSONObject().put("schema", 1).put("nonce", nonce).put("status", "failed")
            .put("scope", "real packaged native protocol/bitmap integration; no UI or timing claim")
        val children = mutableListOf<ObservedPackagedWorkbookChild>()
        val targets = mutableListOf<Bitmap>()
        val images = mutableListOf<Bitmap>()
        var baseline: ByteArray? = null
        var primary: Throwable? = null
        try {
            val fixtureBytes = instrumentation.context.assets.open("office/selection-border-controls.xlsx").use { it.readBytes() }
            baseline = fixtureBytes
            input.writeBytes(fixtureBytes)
            assertEquals("cc8f39019739d966806bab4c0f45ae3bc8162b34e4c7f197a1bbb1625cb362cb", nativeEvidenceSha(input))
            check(module.available())
            report.put("inputSha256", nativeEvidenceSha(input)).put("inputBytes", input.length())
                .put("appSha256", nativeEvidenceSha(File(context.applicationInfo.sourceDir)))
                .put("testsSha256", nativeEvidenceSha(File(instrumentation.context.applicationInfo.sourceDir)))
                .put("rendererSha256", nativeEvidenceSha(module.executable))
                .put("launcherSha256", nativeEvidenceSha(module.launcher))
            var defaultPng = true
            WorkbookProcess(module, input, launch = { builder ->
                check(children.size < 2) { "Unexpected native worker replacement" }
                assertEquals(listOf(module.launcher.path, android.os.Process.myPid().toString(), module.executable.path,
                    "--sheets", input.absolutePath), builder.command())
                for (name in listOf("ALLDOC_FONT_MANIFEST", "ALLDOC_FONT_GENERATION", "ALLDOC_FONT_REPORT",
                    "ALLDOC_DIAGRAM_FONT_PLAN")) assertFalse("Unexpected font input: $name", builder.environment().containsKey(name))
                val child = builder.start() // Ordinary production launcher, no shell or substituted output.
                try { ObservedPackagedWorkbookChild(child, requireNotNull(builder.directory())).also(children::add) }
                catch (failure: Throwable) { retireRenderChild(child, failure); throw failure }
            }, allocateRaster = { width, height ->
                Bitmap.createBitmap(width, height, if (defaultPng) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888)
                    .also(targets::add)
            }).use { process ->
                val signal = CancellationSignal()
                val sheet = process.workbook(signal).sheets.single()
                assertEquals("Border controls", sheet.name)
                val geometry = process.sheet(sheet.index, signal)
                val scale = 1.25
                val viewport = SheetViewport(sheet.index, geometry.columnEdge(2) - 64 / scale + .375,
                    geometry.rowEdge(1) + .125, scale, 128, 64).checked()
                val png = requireNotNull(process.render(viewport, signal, null)).bitmap.also(images::add)
                assertEquals(1, targets.size)
                assertTrue("Unsupported real target is retired before ordinary PNG decode", targets.single().isRecycled)
                assertEquals(Color.rgb(0, 90, 193), png.getPixel(16, 16))
                assertEquals(Color.WHITE, png.getPixel(112, 16))
                defaultPng = false
                val raw = requireNotNull(process.render(viewport, signal, null)).bitmap.also(images::add)
                assertSame("Raw transfers the actual prepared bitmap", targets[1], raw)
                assertFalse("Validated raw publication is opaque", raw.hasAlpha())
                assertNativeTransportPixels(png, raw)
                assertEquals(1, children.size)
                process.pause()
                assertFalse(children[0].isAlive)
                assertTrue(children[0].waited)
                assertFalse(children[0].scratch.exists())
                val replacement = requireNotNull(process.render(viewport, signal, null)).bitmap.also(images::add)
                assertSame(targets[2], replacement)
                assertFalse("Replacement raw publication is opaque", replacement.hasAlpha())
                assertNativeTransportPixels(png, replacement)
                assertEquals(2, children.size)
                assertNotSame(children[0].actual, children[1].actual)
                report.put("viewport", JSONObject().put("sheet", viewport.sheet).put("x", viewport.x).put("y", viewport.y)
                    .put("scale", scale).put("width", viewport.width).put("height", viewport.height)
                    .put("xBits", java.lang.Long.toHexString(viewport.x.toRawBits()))
                    .put("yBits", java.lang.Long.toHexString(viewport.y.toRawBits()))
                    .put("scaleBits", java.lang.Long.toHexString(scale.toRawBits())))
            }
            assertEquals(3, targets.size)
            assertEquals(1, RenderProcess.SLOT.availablePermits())
            val workers = JSONArray()
            for ((index, child) in children.withIndex()) {
                assertFalse(child.isAlive); assertTrue(child.waited)
                assertTrue(child.inputClosed && child.outputClosed && child.errorClosed)
                assertFalse(child.scratch.exists())
                val commands = child.commands()
                val frames = child.frames()
                val startup = frames.first()
                assertEquals(1, startup.kind); assertEquals(0, startup.id)
                assertTrue("Each actual worker must advertise raw", WorkbookWire.supportsRawRaster(startup.json))
                assertEquals(commands.map { it.getInt("id") }, frames.drop(1).map { it.id })
                assertEquals((1..commands.size).toList(), commands.map { it.getInt("id") })
                val renders = commands.filter { it.getString("op") == "render" }
                assertEquals(if (index == 0) 2 else 1, renders.size)
                val replies = JSONArray()
                for ((at, command) in renders.withIndex()) {
                    val isDefault = index == 0 && at == 0
                    val frame = frames.single { it.id == command.getInt("id") }
                    assertEquals(3, frame.kind)
                    assertEquals(!isDefault, command.has("rasterEncoding"))
                    if (isDefault) {
                        assertEquals("png", frame.json.optString("rasterEncoding", "png"))
                        val decoded = requireNotNull(BitmapFactory.decodeByteArray(frame.png, 0, frame.png.size))
                        try { assertNativeTransportPixels(images[0], decoded) } finally { decoded.recycle() }
                    } else {
                        assertEquals(WorkbookWire.RAW_ENCODING, command.getString("rasterEncoding"))
                        assertEquals(WorkbookWire.RAW_ENCODING, frame.json.getString("rasterEncoding"))
                        assertEquals(128 * 4, frame.json.getInt("rowBytes"))
                        assertEquals(128 * 64 * 4, frame.png.size)
                        for (alpha in 3 until frame.png.size step 4) assertEquals((-1).toByte(), frame.png[alpha])
                        val pixels = ByteBuffer.allocate(128 * 64 * 4)
                        images[if (index == 0) 1 else 2].copyPixelsToBuffer(pixels)
                        assertArrayEquals(frame.png, pixels.array())
                    }
                    replies.put(JSONObject().put("request", command).put("responseId", frame.id)
                        .put("encoding", frame.json.optString("rasterEncoding", "png")).put("payloadBytes", frame.png.size)
                        .put("argbSha256", nativePixelSha(images[if (index == 0) at else 2])))
                }
                workers.put(JSONObject().put("worker", index + 1).put("startupId", startup.id)
                    .put("rasterEncodings", startup.json.getJSONArray("rasterEncodings"))
                    .put("renderExchanges", replies).put("terminalWaited", true).put("scratchRemoved", true))
            }
            report.put("workers", workers).put("wholePixelParity", true).put("authoredBlueWhite", true)
                .put("pixelIdentity", JSONObject().put("schema", 1).put("algorithm", "SHA-256")
                    .put("bytes", "row-major-top-left-A-R-G-B-u8").put("colorSpace", "Bitmap.getPixels-sRGB")
                    .put("width", 128).put("height", 64).put("hashedBytes", 128 * 64 * 4)
                    .put("timingClaim", false))
            report.put("fontIdentity", nativePlatformFontIdentity()
                .put("bundledFontsBoundByRendererSha256", report.getString("rendererSha256")))
                .put("sdk", android.os.Build.VERSION.SDK_INT).put("fingerprint", android.os.Build.FINGERPRINT)
            assertArrayEquals(baseline, input.readBytes())
            report.put("sourceUnchanged", true).put("status", "passed")
        } catch (failure: Throwable) {
            primary = failure
            report.put("error", failure.toString().take(1024)); throw failure
        } finally {
            var cleanupFailure: Throwable? = null
            fun cleanup(action: () -> Unit) {
                try { action() } catch (failure: Throwable) {
                    if (primary != null) primary?.addSuppressed(failure)
                    else if (cleanupFailure == null) cleanupFailure = failure
                    else cleanupFailure?.addSuppressed(failure)
                }
            }
            images.forEach { image -> cleanup { if (!image.isRecycled) image.recycle() } }
            targets.forEach { image -> cleanup { if (!image.isRecycled) image.recycle() } }
            children.forEach { child -> cleanup { if (child.isAlive) retireRenderChild(child)?.let { throw it } } }
            cleanup {
                report.put("allChildrenTerminal", children.all { !it.isAlive && it.waited })
                    .put("permitAvailable", RenderProcess.SLOT.availablePermits())
                    .put("ownedBitmapsRecycled", (images + targets).all { it.isRecycled })
                baseline?.let { original -> if (input.exists()) {
                    val unchanged = original.contentEquals(input.readBytes())
                    report.put("sourceUnchanged", unchanged); check(unchanged)
                } }
            }
            cleanup { check(!input.exists() || input.delete()) }
            cleanup { check(scratch.deleteRecursively()) }
            cleanup {
                cleanupFailure?.let { report.put("status", "failed").put("cleanupError", it.toString().take(1024)) }
                val bytes = report.toString(2).toByteArray()
                check(bytes.size <= 65536)
                File(directory, "report.json").writeBytes(bytes)
            }
            if (primary == null) cleanupFailure?.let { throw it }
        }
    }

    @Test fun rawCapabilityIsPerStartupAndOversizedOrUnadvertisedRequestsStayPng() {
        val advertised = JSONObject().put("rasterEncodings", JSONArray(listOf("png", WorkbookWire.RAW_ENCODING)))
        assertTrue(WorkbookWire.supportsRawRaster(advertised))
        assertFalse(WorkbookWire.supportsRawRaster(JSONObject())) // replacement legacy worker
        assertFalse(WorkbookWire.supportsRawRaster(JSONObject().put("rasterEncodings", JSONArray(listOf("rgba-v2")))))
        val viewport = SheetViewport(3, 0.0, 0.0, 1.0, 3, 2)
        assertNull(WorkbookWire.prepareRawTarget(viewport, false))
        assertNull(WorkbookWire.prepareRawTarget(viewport.copy(width = 2049, height = 2048), true))
        val target = requireNotNull(WorkbookWire.prepareRawTarget(viewport, true))
        try { assertEquals(24, target.bitmap.allocationByteCount); assertEquals(12, target.bitmap.rowBytes) }
        finally { target.close() }
        assertTrue(target.bitmap.isRecycled)
    }

    @Test fun rawOpaqueOddWidthPixelsMatchPngIncludingCompositedImageAndFractionalEdges() {
        val viewport = SheetViewport(3, .375, .125, 1.25, 7, 5)
        val original = Bitmap.createBitmap(7, 5, Bitmap.Config.ARGB_8888)
        val authored = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        try {
            original.eraseColor(Color.WHITE)
            authored.setPixels(intArrayOf(0x8040a0e0.toInt(), Color.RED, 0x2030d040, Color.BLUE), 0, 2, 0, 0, 2, 2)
            val canvas = Canvas(original)
            paint.color = Color.BLACK
            canvas.drawRect(0f, 0f, 3.375f, 5f, paint)
            canvas.drawBitmap(authored, 2.125f, .375f, paint)
            val bytes = ByteArray(original.byteCount).also { original.copyPixelsToBuffer(ByteBuffer.wrap(it)) }
            assertEquals(7 * 5 * 4, bytes.size)
            for (a in 3 until bytes.size step 4) assertEquals(255, bytes[a].toInt() and 255)
            val png = ByteArrayOutputStream().use { check(original.compress(Bitmap.CompressFormat.PNG, 100, it)); it.toByteArray() }
            val expected = requireNotNull(BitmapFactory.decodeByteArray(png, 0, png.size))
            val target = requireNotNull(WorkbookWire.prepareRawTarget(viewport, true))
            val frame = WorkbookWire.read(ByteArrayInputStream(framed(rawFrame(viewport, bytes))))
            val palette = WorksheetReaderPalette(Color.BLACK, Color.WHITE)
            frame.json.put("readerPalette", palette.json().put("applied", true))
            val decoded = try {
                requireNotNull(WorkbookWire.decodeRaster(frame, viewport, CancellationSignal(), null,
                    decodeFull = { error("Raw pixels must never enter PNG decode") }, reader = palette, raw = target))
            } finally { target.close() }
            try {
                assertSame(target.bitmap, decoded.bitmap)
                assertFalse(decoded.bitmap.isRecycled)
                assertTrue(decoded.semanticApplied)
                assertFalse("Validated composited raw pixels are opaque", decoded.bitmap.hasAlpha())
                assertEquals(expected.density, decoded.bitmap.density)
                assertEquals(expected.colorSpace, decoded.bitmap.colorSpace)
                for (y in 0 until 5) for (x in 0 until 7) assertEquals("pixel $x,$y", expected.getPixel(x, y), decoded.bitmap.getPixel(x, y))
                assertEquals(Color.BLACK, decoded.bitmap.getPixel(0, 4))
                assertEquals(Color.WHITE, decoded.bitmap.getPixel(6, 4))
            } finally { decoded.bitmap.recycle(); expected.recycle() }
        } finally { original.recycle(); authored.recycle() }
    }

    @Test fun rawTileReplyCopiesOnlyOrderedCropsIncludingNonzeroOffsetAndOddStride() {
        val viewport = SheetViewport(3, 0.0, 0.0, 1.0, 7, 5)
        val crops = listOf(Rect(4, 2, 7, 5), Rect(0, 1, 7, 2), Rect(0, 0, 3, 1))
        val source = Bitmap.createBitmap(7, 5, Bitmap.Config.ARGB_8888)
        val allocated = mutableListOf<Bitmap>()
        try {
            for (y in 0 until 5) for (x in 0 until 7)
                source.setPixel(x, y, Color.rgb(17 * x, 23 * y, 13 * x + 9 * y))
            source.setHasAlpha(false)
            val bytes = ByteArray(source.byteCount).also { source.copyPixelsToBuffer(ByteBuffer.wrap(it)) }
            val palette = WorksheetReaderPalette(Color.BLACK, Color.WHITE)
            val frame = rawFrame(viewport, bytes).also {
                it.json.put("readerPalette", palette.json().put("applied", true))
            }
            val child = ScriptedWorkbookChild(workerStartup(true), listOf(framed(frame)))
            withScriptedWorkbook(listOf(child), allocate = { width, height ->
                Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also(allocated::add)
            }) { process ->
                val reply = requireNotNull(process.renderPatch(viewport, CancellationSignal(), null, palette, crops))
                assertTrue(reply.semanticApplied)
                val packet = reply.pixels as WorksheetPatchPixels.RawTiles
                assertTrue(allocated.all { it.getPixel(0, 0) == Color.TRANSPARENT })
                assertEquals(1, RenderProcess.SLOT.availablePermits())
                val tiles = packet.use { it.copyTiles { bitmaps -> bitmaps } }
                assertEquals(listOf(3 to 3, 7 to 1, 3 to 1), allocated.map { it.width to it.height })
                for ((index, tile) in tiles.withIndex()) {
                    assertSame(allocated[index], tile)
                    assertFalse(tile.isRecycled)
                    val crop = crops[index]
                    val expected = Bitmap.createBitmap(source, crop.left, crop.top, crop.width(), crop.height())
                    try {
                        assertFalse(tile.hasAlpha())
                        assertEquals(expected.colorSpace, tile.colorSpace)
                        assertEquals(expected.density, tile.density)
                        for (y in 0 until tile.height) for (x in 0 until tile.width)
                            assertEquals("crop $index pixel $x,$y", expected.getPixel(x, y), tile.getPixel(x, y))
                    } finally { expected.recycle() }
                }
                assertEquals(1, child.commands.size)
                assertEquals(WorkbookWire.RAW_ENCODING, child.commands.single().getString("rasterEncoding"))
            }
        } finally {
            allocated.filterNot { it.isRecycled }.forEach(Bitmap::recycle)
            source.recycle()
        }
    }

    @Test fun denseSingleRowCropsCopyDirectlyWithNonzeroOffsetsInRequestedOrder() {
        val viewport = SheetViewport(3, 0.0, 0.0, 1.0, 7, 2)
        val crops = listOf(Rect(3, 1, 7, 2), Rect(0, 0, 3, 1), Rect(3, 0, 7, 1), Rect(0, 1, 3, 2))
        val source = Bitmap.createBitmap(7, 2, Bitmap.Config.ARGB_8888)
        val allocated = mutableListOf<Bitmap>()
        try {
            for (y in 0 until 2) for (x in 0 until 7)
                source.setPixel(x, y, Color.rgb(17 * x, 83 * y, 13 * x + 9 * y))
            source.setHasAlpha(false)
            val bytes = ByteArray(source.byteCount).also { source.copyPixelsToBuffer(ByteBuffer.wrap(it)) }
            val raw = requireNotNull(WorkbookWire.prepareRawTiles(viewport, crops, true, { width, height ->
                Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also(allocated::add)
            }) {})
            val patch = raw.use {
                requireNotNull(WorkbookWire.decodePatch(rawFrame(viewport, bytes), viewport, CancellationSignal(), null,
                    decodeFull = { error("Direct crops must not decode a full PNG") }, raw = it))
            }
            patch.pixels.use { pixels ->
                assertTrue("Dense contiguous crops need no scratch or full bitmap fallback", pixels is WorksheetPatchPixels.RawTiles)
                assertEquals(crops.map { it.width() to it.height() }, allocated.map { it.width to it.height })
                assertEquals(source.byteCount, allocated.sumOf { it.allocationByteCount })
                assertTrue("Copy remains deferred until publication", allocated.all { it.getPixel(0, 0) == Color.TRANSPARENT })
                (pixels as WorksheetPatchPixels.RawTiles).copyTiles { tiles ->
                    for ((index, tile) in tiles.withIndex()) {
                        assertSame(allocated[index], tile)
                        assertFalse(tile.hasAlpha())
                        assertEquals(source.colorSpace, tile.colorSpace)
                        assertEquals(source.density, tile.density)
                        val crop = crops[index]
                        for (x in 0 until crop.width()) assertEquals("crop $index pixel $x",
                            source.getPixel(crop.left + x, crop.top), tile.getPixel(x, 0))
                    }
                }
            }
            assertTrue("Successfully published tiles retain ownership", allocated.none { it.isRecycled })
        } finally {
            allocated.filterNot { it.isRecycled }.forEach(Bitmap::recycle)
            source.recycle()
        }
    }

    @Test fun rawTilePngFallbackAndDenseStridedCropsKeepOneRenderPerRequest() {
        val viewport = SheetViewport(3, 0.0, 0.0, 1.0, 7, 5)
        val narrow = listOf(Rect(4, 2, 7, 5))
        val dense = listOf(Rect(0, 0, 4, 5), Rect(4, 0, 7, 5))
        val png = opaqueReply(viewport, false)
        val raw = WorkbookWire.read(ByteArrayInputStream(opaqueReply(viewport, true)))
        val child = ScriptedWorkbookChild(workerStartup(true), listOf(png, framed(raw.copy(id = 2))))
        val allocated = mutableListOf<Bitmap>()
        val allocationWidths = mutableListOf<Int>()
        try {
            withScriptedWorkbook(listOf(child), allocate = { width, height ->
                allocationWidths.add(width)
                Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also(allocated::add)
            }) { process ->
                val pngReply = requireNotNull(process.renderPatch(viewport, CancellationSignal(), null, null, narrow))
                pngReply.pixels.use {
                    assertTrue(allocated.single().isRecycled)
                    val bitmap = (it as WorksheetPatchPixels.Full).bitmap
                    assertEquals(Color.RED, bitmap.getPixel(6, 4))
                }
                val rawReply = requireNotNull(process.renderPatch(viewport, CancellationSignal(), null, null, dense))
                rawReply.pixels.use {
                    assertEquals(listOf(3, 7), allocationWidths)
                    assertSame(allocated.last(), (it as WorksheetPatchPixels.Full).bitmap)
                }
                assertEquals(listOf(1, 2), child.commands.map { it.getInt("id") })
                assertTrue(child.commands.all { it.getString("rasterEncoding") == WorkbookWire.RAW_ENCODING })
            }
        } finally { allocated.filterNot { it.isRecycled }.forEach(Bitmap::recycle) }
    }

    private enum class PartialRawTileAllocation { UNSUPPORTED_LAYOUT, ALLOCATION_FAILURE, CANCELLED }

    @Test fun partialRawTileAllocationRetiresTargetsBeforeFallbackOrFailure() {
        val viewport = SheetViewport(3, 0.0, 0.0, 1.0, 7, 5)
        // Both crops fit the direct-tile memory gate and their sizes differ from the full patch.
        val crops = listOf(Rect(4, 2, 7, 5), Rect(0, 1, 7, 2))
        val sizes = listOf(3 to 3, 7 to 1, 7 to 5)
        val expectedPixels = IntArray(viewport.width * viewport.height) { Color.rgb(7 * it, 5 * it, 3 * it) }
        val raw = ByteArray(expectedPixels.size * 4) { byte ->
            val shift = when (byte % 4) { 0 -> 16; 1 -> 8; 2 -> 0; else -> 24 }
            (expectedPixels[byte / 4] ushr shift).toByte()
        }
        for (mode in PartialRawTileAllocation.entries) {
            val fallback = mode == PartialRawTileAllocation.UNSUPPORTED_LAYOUT
            val replies = if (fallback) listOf(framed(rawFrame(viewport, raw))) else emptyList()
            val child = ScriptedWorkbookChild(workerStartup(true), replies)
            val signal = CancellationSignal()
            val allocationFailure = OutOfMemoryError("Second raw tile allocation fixture")
            val allocated = mutableListOf<Bitmap>()
            var attempts = 0
            try {
                withScriptedWorkbook(listOf(child), allocate = { width, height ->
                    val attempt = attempts++
                    assertEquals(sizes[attempt], width to height)
                    when (attempt) {
                        1 -> {
                            assertFalse("The first valid target is still owned before the second allocation",
                                allocated.single().isRecycled)
                            if (mode == PartialRawTileAllocation.ALLOCATION_FAILURE) throw allocationFailure
                        }
                        2 -> {
                            assertTrue("Only layout rejection can allocate a fallback", fallback)
                            assertEquals(2, allocated.size)
                            assertTrue("Both tile targets must be recycled before allocating the full target",
                                allocated.all { it.isRecycled })
                            assertTrue("Fallback preparation precedes the request", child.commands.isEmpty())
                        }
                    }
                    val config = if (attempt == 1 && fallback) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888
                    Bitmap.createBitmap(width, height, config).also {
                        allocated.add(it)
                        if (attempt == 1 && mode == PartialRawTileAllocation.CANCELLED) signal.cancel()
                    }
                }) { process ->
                    when (mode) {
                        PartialRawTileAllocation.UNSUPPORTED_LAYOUT -> {
                            val reply = requireNotNull(process.renderPatch(viewport, signal, null, null, crops))
                            reply.pixels.use {
                                val bitmap = (it as WorksheetPatchPixels.Full).bitmap
                                assertSame(allocated.last(), bitmap)
                                assertEquals(viewport.width, bitmap.width)
                                assertEquals(viewport.height, bitmap.height)
                                assertFalse(bitmap.hasAlpha())
                                val actual = IntArray(expectedPixels.size)
                                bitmap.getPixels(actual, 0, viewport.width, 0, 0, viewport.width, viewport.height)
                                assertArrayEquals(expectedPixels, actual)
                            }
                            val command = child.commands.single()
                            assertEquals(1, command.getInt("id"))
                            assertEquals(WorkbookWire.RAW_ENCODING, command.getString("rasterEncoding"))
                            assertEquals(3, attempts)
                        }
                        PartialRawTileAllocation.ALLOCATION_FAILURE ->
                            assertSame(allocationFailure, assertThrows(OutOfMemoryError::class.java) {
                                process.renderPatch(viewport, signal, null, null, crops)
                            })
                        PartialRawTileAllocation.CANCELLED ->
                            assertThrows(OperationCanceledException::class.java) {
                                process.renderPatch(viewport, signal, null, null, crops)
                            }
                    }
                    if (!fallback) {
                        assertEquals(2, attempts)
                        assertEquals(if (mode == PartialRawTileAllocation.CANCELLED) 2 else 1, allocated.size)
                        assertTrue(child.commands.isEmpty())
                        assertFalse(child.isAlive)
                        assertTrue(child.waited)
                    }
                    assertTrue(allocated.all { it.isRecycled })
                    assertEquals(1, RenderProcess.SLOT.availablePermits())
                }
            } finally { allocated.filterNot { it.isRecycled }.forEach(Bitmap::recycle) }
        }
    }

    @Test fun rawTileReplyRejectsOffCropAlphaAndRecyclesAllUnpublishedTilesOnInvalidation() {
        val viewport = SheetViewport(3, 0.0, 0.0, 1.0, 7, 5)
        val crops = listOf(Rect(4, 2, 7, 5), Rect(0, 1, 7, 2))
        val opaque = ByteArray(7 * 5 * 4) { if (it % 4 == 0 || it % 4 == 3) (-1).toByte() else 0 }
        val allocated = mutableListOf<Bitmap>()
        fun targets() = requireNotNull(WorkbookWire.prepareRawTiles(viewport, crops, true, { width, height ->
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also(allocated::add)
        }) {})
        try {
            val invalid = opaque.copyOf().apply { this[3] = 0 } // Pixel (0,0) belongs to neither crop.
            targets().use { raw ->
                rejects { WorkbookWire.decodePatch(rawFrame(viewport, invalid), viewport, CancellationSignal(), null, raw = raw) }
                assertTrue(allocated.all { it.getPixel(0, 0) == Color.TRANSPARENT })
            }
            assertTrue(allocated.all { it.isRecycled })
            allocated.clear()

            val admission = SheetRenderAdmission(setOf(1))
            val late = targets().use { raw ->
                requireNotNull(WorkbookWire.decodePatch(rawFrame(viewport, opaque), viewport, CancellationSignal(),
                    admission, raw = raw)).pixels as WorksheetPatchPixels.RawTiles
            }
            late.use { packet ->
                admission.updateMissingVisible(setOf(2))
                try {
                    packet.copyTiles { fail("Superseded reply transferred pixels") }
                    fail("Superseded reply must throw")
                } catch (_: SheetRenderSuperseded) { }
                assertTrue(allocated.all { it.isRecycled })
            }
            allocated.clear()

            val signal = CancellationSignal()
            val interrupted = targets().use { raw ->
                requireNotNull(WorkbookWire.decodePatch(rawFrame(viewport, opaque), viewport, signal, null, raw = raw,
                    checkCurrent = {
                        if (allocated.first().getPixel(0, 0) == Color.RED) signal.cancel()
                        signal.throwIfCanceled()
                    })).pixels as WorksheetPatchPixels.RawTiles
            }
            interrupted.use { packet ->
                try {
                    packet.copyTiles { fail("Cancelled tile copy transferred pixels") }
                    fail("Cancellation after first tile copy must throw")
                } catch (_: OperationCanceledException) { }
                assertTrue(allocated.all { it.isRecycled })
            }
        } finally { allocated.filterNot { it.isRecycled }.forEach(Bitmap::recycle) }
    }

    @Test fun copiedRequiredRawTilesRemainAvailableAcrossTransientScaleObsolescence() {
        val viewport = SheetViewport(3, 0.0, 0.0, 1.0, 7, 5)
        val crops = listOf(Rect(4, 2, 7, 5))
        val bytes = ByteArray(7 * 5 * 4) { if (it % 4 == 0 || it % 4 == 3) (-1).toByte() else 0 }
        var scaleObsolete = false
        val admission = SheetRenderAdmission(emptySet<Int>()) { scaleObsolete }
        val raw = requireNotNull(WorkbookWire.prepareRawTiles(viewport, crops, true, { w, h ->
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        }) {})
        val packet = raw.use {
            requireNotNull(WorkbookWire.decodePatch(rawFrame(viewport, bytes), viewport, CancellationSignal(),
                admission, raw = it)).pixels as WorksheetPatchPixels.RawTiles
        }
        packet.use {
            scaleObsolete = true
            val tile = it.copyTiles { outputs ->
                // Model the reversal before the reader's second Main-thread freshness check.
                scaleObsolete = false
                outputs.single()
            }
            try { assertEquals(Color.RED, tile.getPixel(2, 2)) } finally { tile.recycle() }
        }
    }

    @Test fun negotiatedPngFallbackRecyclesUnusedRawTargetBeforeFullDecode() {
        val viewport = SheetViewport(3, 0.0, 0.0, 1.0, 3, 2)
        val source = Bitmap.createBitmap(3, 2, Bitmap.Config.ARGB_8888)
        val png = try {
            source.eraseColor(Color.MAGENTA)
            ByteArrayOutputStream().use { check(source.compress(Bitmap.CompressFormat.PNG, 100, it)); it.toByteArray() }
        } finally { source.recycle() }
        for (legacy in listOf(false, true)) {
            val target = requireNotNull(WorkbookWire.prepareRawTarget(viewport, true))
            val frame = rawFrame(viewport, png).also {
                if (legacy) it.json.remove("rasterEncoding") else it.json.put("rasterEncoding", "png")
                it.json.remove("rowBytes")
            }
            var calls = 0
            val decoded = try {
                requireNotNull(WorkbookWire.decodeRaster(frame, viewport, CancellationSignal(), null,
                    decodeFull = {
                        calls++
                        assertTrue("Fallback must release preallocated pixels before decoding PNG", target.bitmap.isRecycled)
                        BitmapFactory.decodeByteArray(it, 0, it.size)
                    }, raw = target))
            } finally { target.close() }
            try { assertEquals(1, calls); assertEquals(Color.MAGENTA, decoded.bitmap.getPixel(1, 1)) }
            finally { decoded.bitmap.recycle() }
        }
    }

    @Test fun obsoleteRawReplyDrainsAndReturnsTargetWithoutCopyingFollowingUsefulFrame() {
        val viewport = SheetViewport(3, 0.0, 0.0, 1.0, 3, 2)
        val bytes = ByteArray(24) { if (it % 4 == 0 || it % 4 == 3) (-1).toByte() else 0 }
        for (optional in listOf(false, true)) {
            var obsolete = !optional
            val admission = if (optional) SheetRenderAdmission(setOf("old")) else SheetRenderAdmission<String>(emptySet()) { obsolete }
            if (optional) admission.updateMissingVisible(setOf("new"))
            val stream = ByteArrayInputStream(framed(rawFrame(viewport, bytes)) + framed(rawFrame(viewport, bytes, 2)))
            val first = WorkbookWire.read(stream)
            val target = requireNotNull(WorkbookWire.prepareRawTarget(viewport, true))
            try {
                assertNull(WorkbookWire.decodeRaster(first, viewport, CancellationSignal(), admission,
                    decodeFull = { error("No PNG decode") }, raw = target))
                assertEquals("Preallocated raw pixels remain untouched", Color.TRANSPARENT, target.bitmap.getPixel(1, 1))
                assertThrows(OperationCanceledException::class.java) {
                    WorkbookWire.decodeRaster(first, viewport, CancellationSignal().apply { cancel() }, admission, raw = target)
                }
            } finally { target.close() }
            assertTrue(target.bitmap.isRecycled)
            obsolete = false
            val second = WorkbookWire.read(stream)
            assertEquals(2, second.id); assertEquals(-1, stream.read())
            val next = requireNotNull(WorkbookWire.prepareRawTarget(viewport, true))
            val image = try { requireNotNull(WorkbookWire.decodeRaster(second, viewport, CancellationSignal(), null, raw = next)) }
                finally { next.close() }
            try { assertEquals(Color.RED, image.bitmap.getPixel(1, 1)) } finally { image.bitmap.recycle() }
        }
    }

    @Test fun malformedRawAndCancellationAfterCopyReleaseOnlyUnpublishedTarget() {
        val viewport = SheetViewport(3, 0.0, 0.0, 1.0, 3, 2)
        val bytes = ByteArray(24) { if (it % 4 == 0 || it % 4 == 3) (-1).toByte() else 0 }
        val mutations: List<(WorkbookWire.Frame) -> WorkbookWire.Frame> = listOf(
            { it.copy(png = it.png.copyOf(20)) },
            { it.also { f -> f.json.put("rowBytes", 13) } },
            { it.also { f -> f.json.put("rowBytes", 12.5) } },
            { it.also { f -> f.json.put("rasterEncoding", "unknown") } },
            { it.copy(png = it.png.clone().also { data -> data[3] = 127 }) },
        )
        for (mutate in mutations) {
            val target = requireNotNull(WorkbookWire.prepareRawTarget(viewport, true))
            try { assertThrows(IllegalStateException::class.java) {
                WorkbookWire.decodeRaster(mutate(rawFrame(viewport, bytes)), viewport, CancellationSignal(), null, raw = target)
            } } finally { target.close() }
            assertTrue(target.bitmap.isRecycled)
        }
        assertThrows(IllegalStateException::class.java) {
            WorkbookWire.decodeRaster(rawFrame(viewport, bytes), viewport, CancellationSignal(), null)
        }
        val target = requireNotNull(WorkbookWire.prepareRawTarget(viewport, true))
        val signal = CancellationSignal()
        try { assertThrows(OperationCanceledException::class.java) {
            WorkbookWire.decodeRaster(rawFrame(viewport, bytes), viewport, signal, null, raw = target, checkCurrent = {
                if (target.bitmap.getPixel(0, 0) == Color.RED) signal.cancel()
                signal.throwIfCanceled()
            })
        } } finally { target.close() }
        assertTrue(target.bitmap.isRecycled)
    }

    @Test fun rawOpacityScanCoversFourLanesTailsAndChunkBoundaryBeforeCopy() {
        for ((width, height) in listOf(1 to 1, 2 to 1, 3 to 1, 5 to 1, 6 to 1, 7 to 1, 129 to 129)) {
            val viewport = SheetViewport(3, 0.0, 0.0, 1.0, width, height)
            val count = width * height
            val bytes = ByteArray(count * 4) { if (it % 4 == 0 || it % 4 == 3) (-1).toByte() else 0 }
            val invalidAt = ((0 until minOf(count, 7)).toList() + listOf(16383, 16384, count - 1))
                .filter { it in 0 until count }.distinct()
            for (pixel in invalidAt) for (alpha in listOf(0, 127, 254)) {
                val target = requireNotNull(WorkbookWire.prepareRawTarget(viewport, true))
                bytes[pixel * 4 + 3] = alpha.toByte()
                try {
                    assertThrows(IllegalStateException::class.java) {
                        WorkbookWire.decodeRaster(rawFrame(viewport, bytes), viewport, CancellationSignal(), null, raw = target)
                    }
                    assertEquals(Color.TRANSPARENT, target.bitmap.getPixel(0, 0))
                    assertTrue("Rejected bytes must not mark the target opaque", target.bitmap.hasAlpha())
                    assertFalse(target.bitmap.isRecycled)
                } finally { target.close(); bytes[pixel * 4 + 3] = (-1).toByte() }
                assertTrue(target.bitmap.isRecycled)
            }
            val target = requireNotNull(WorkbookWire.prepareRawTarget(viewport, true))
            val image = try { requireNotNull(WorkbookWire.decodeRaster(rawFrame(viewport, bytes), viewport,
                CancellationSignal(), null, raw = target)) } finally { target.close() }
            try {
                val actual = IntArray(count)
                image.bitmap.getPixels(actual, 0, width, 0, 0, width, height)
                assertArrayEquals(IntArray(count) { Color.RED }, actual)
            } finally { image.bitmap.recycle() }
        }
    }

    @Test fun rawOpacityScanChecksCancellationAndOwnerAtNextChunkBeforeCopy() {
        val viewport = SheetViewport(3, 0.0, 0.0, 1.0, 129, 129)
        val bytes = ByteArray(129 * 129 * 4) { if (it % 4 == 0 || it % 4 == 3) (-1).toByte() else 0 }
        // Invalid alpha in chunk one precedes the next checkpoint; chunk two follows it.
        for (invalidAlphaOffset in listOf(3, 0x10000 + 3)) for (cancel in listOf(true, false)) {
            bytes[invalidAlphaOffset] = 0
            val target = requireNotNull(WorkbookWire.prepareRawTarget(viewport, true))
            val signal = CancellationSignal()
            var checks = 0
            val failure = IOException("Worksheet owner replaced at chunk boundary")
            try {
                val actual = assertThrows(Exception::class.java) {
                    WorkbookWire.decodeRaster(rawFrame(viewport, bytes), viewport, signal, null, raw = target,
                        checkCurrent = {
                            checks++ // Pre-decode admission, then the first and second chunk checkpoints.
                            if (checks == 3) {
                                if (cancel) { signal.cancel(); signal.throwIfCanceled() } else throw failure
                            }
                        })
                }
                if (invalidAlphaOffset == 3) {
                    assertTrue(actual is IllegalStateException)
                    assertEquals("Reject invalid alpha before the next chunk checkpoint", 2, checks)
                } else {
                    if (cancel) assertTrue(actual is OperationCanceledException) else assertSame(failure, actual)
                    assertEquals(3, checks)
                }
                assertEquals(Color.TRANSPARENT, target.bitmap.getPixel(0, 0))
                assertFalse(target.bitmap.isRecycled)
            } finally { target.close(); bytes[invalidAlphaOffset] = (-1).toByte() }
            assertTrue(target.bitmap.isRecycled)
        }
    }

    @Test fun readerPaletteRequiresExactAcknowledgementAndKeepsOriginalUnstyled() {
        val dark = requireNotNull(WorksheetReaderPalette.forSettings(
            app.smallthingz.alldoc.theme.ThemeSettings(app.smallthingz.alldoc.theme.ReadingMode.ADAPTIVE)))
        assertNull(WorksheetReaderPalette.forSettings(
            app.smallthingz.alldoc.theme.ThemeSettings(app.smallthingz.alldoc.theme.ReadingMode.ORIGINAL)))
        assertFalse(WorkbookWire.readerApplied(JSONObject(), null))
        val receipt = JSONObject().put("readerPalette", dark.json().put("applied", true))
        assertTrue(WorkbookWire.readerApplied(receipt, dark))
        rejects { WorkbookWire.readerApplied(JSONObject(), dark) }
        rejects { WorkbookWire.readerApplied(receipt, null) }
        rejects { WorkbookWire.readerApplied(receipt, dark.copy(paper = dark.paper xor 1)) }
        rejects { WorkbookWire.readerApplied(JSONObject().put("readerPalette", dark.json()), dark) }
        rejects { WorkbookWire.readerApplied(JSONObject().put("readerPalette", dark.json().put("applied", "true")), dark) }
        rejects { WorkbookWire.readerApplied(JSONObject().put("readerPalette", dark.json().put("version", 2).put("applied", true)), dark) }
        assertFalse(WorkbookWire.readerApplied(JSONObject().put("readerPalette", dark.json().put("applied", false)), dark))
    }

    @Test fun omittedMergeMetadataIsBoundedAndPreservesKnownSelections() {
        val json = sheet()
        val info = WorkbookWire.sheet(json)
        assertNull(WorkbookWire.omittedMergeBounds(json, info))
        assertNull(WorkbookWire.omittedMergeBounds(json.put("omittedMergeBounds", JSONObject.NULL), info))
        json.put("omittedMergeBounds", JSONArray(listOf(2, 0, 3, 1)))
        val omitted = WorkbookWire.omittedMergeBounds(json, info)
        assertEquals(SheetCellRange(3, 2, 0, 3, 1), omitted)
        val geometry = SheetGeometry(info, omittedMergeBounds = omitted)
        assertTrue(geometry.canCopySelection(SheetCellRange(3, 2, 1)))
        assertFalse(geometry.canCopySelection(SheetCellRange(3, 2, 0, 3, 1)))
        assertTrue(geometry.canCopySelection(SheetCellRange(3, 0, 0, 1, 1)))
        for (invalid in listOf(listOf(-1, 0, 3, 1), listOf(3, 0, 2, 1),
            listOf(2, 0, 4, 1), listOf(2, 0, 3, 2), listOf(2, 0, 3))) {
            rejects { WorkbookWire.omittedMergeBounds(json.put("omittedMergeBounds", JSONArray(invalid)), info) }
        }
        rejects { WorkbookWire.omittedMergeBounds(json.put("omittedMergeBounds", "invalid"), info) }
    }

    @Test fun visibleSheetIndicesAndHiddenRowGeometryRemainExact() {
        val workbook = WorkbookWire.workbook(JSONObject().put("version", 1).put("activeSheet", 7)
            .put("sheets", JSONArray().put(sheet()).put(sheet(7))).put("warnings", JSONArray()))
        assertEquals(listOf(3, 7), workbook.sheets.map { it.index })
        assertEquals(7, workbook.activeSheet)
        val json = sheet().put("rowEdges", JSONArray(listOf(0.0, 0.0, 12.0, 12.0, 30.0)))
            .put("columnEdges", JSONArray(listOf(0.0, 40.0, 100.0)))
        val geometry = SheetGeometry(WorkbookWire.sheet(json), WorkbookWire.edges(json, "rowEdges", 4, 30.0),
            WorkbookWire.edges(json, "columnEdges", 2, 100.0))
        assertEquals(1, geometry.rowAt(0.0))
        assertEquals(1, geometry.rowAt(11.999))
        assertEquals(3, geometry.rowAt(12.0))
        assertEquals(3, geometry.rowAt(100.0))
        assertEquals(1, geometry.columnAt(40.0))
        assertEquals(12.0, geometry.rowEdge(3), 0.0)
        rejects { WorkbookWire.edges(json.put("rowEdges", JSONArray(listOf(0, 4, 2, 12, 30))), "rowEdges", 4, 30.0) }
    }

    @Test fun framesAreBoundedBeforeAllocationAndRejectTruncation() {
        val json = "{}".toByteArray()
        val frame = WorkbookWire.read(ByteArrayInputStream(header(2, 2) + json))
        assertEquals(2, frame.kind); assertEquals(1, frame.id); assertEquals(0, frame.png.size)
        rejects { WorkbookWire.read(ByteArrayInputStream(header(1, 512 * 1024 + 1))) }
        rejects { WorkbookWire.read(ByteArrayInputStream(header(3, 2, DocRenderCore.OUTPUT_LIMIT + 1))) }
        rejects { WorkbookWire.read(ByteArrayInputStream(header(2, 2, 1) + json + byteArrayOf(0))) }
        rejects { WorkbookWire.read(ByteArrayInputStream(header(3, 2, 4) + json)) }
        rejects { WorkbookWire.read(ByteArrayInputStream(header(1, 2) + byteArrayOf(0xc0.toByte(), 0x80.toByte()))) }
        rejects { WorkbookWire.read(ByteArrayInputStream(header(2, 2).copyOf(19))) }
    }

    @Test fun staleScaleSkipsOnlyFullDecodeAndLeavesTheFollowingFrameIntact() {
        val viewport = SheetViewport(3, 12.0, 24.0, 2.0, 8, 8)
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val png = try {
            bitmap.eraseColor(Color.MAGENTA)
            ByteArrayOutputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                it.toByteArray()
            }
        } finally { bitmap.recycle() }
        val metadata = JSONObject().put("sheet", 3).put("x", 12.0).put("y", 24.0)
            .put("scale", 2.0).put("width", 8).put("height", 8).toString().toByteArray()
        val stream = ByteArrayInputStream(header(3, metadata.size, png.size) + metadata + png +
            header(3, metadata.size, png.size, id = 2) + metadata + png)
        val first = WorkbookWire.read(stream)
        val signal = CancellationSignal()
        var latestScale = 3.0
        val admission = SheetRenderAdmission(emptySet<Unit>()) { latestScale != viewport.scale }
        val unexpectedDecode: (ByteArray) -> Bitmap? = { error("Full PNG decode must be skipped") }

        assertThrows(IllegalStateException::class.java) {
            WorkbookWire.decodeRaster(first, viewport.copy(x = 13.0), signal, admission, unexpectedDecode)
        }
        val wrongSize = viewport.copy(width = 9)
        val wrongBounds = first.copy(json = JSONObject(first.json.toString()).put("width", wrongSize.width))
        assertThrows(IllegalStateException::class.java) {
            WorkbookWire.decodeRaster(wrongBounds, wrongSize, signal, admission, unexpectedDecode)
        }
        assertNull(WorkbookWire.decodeRaster(first, viewport, signal, admission, unexpectedDecode))
        assertFalse(signal.isCanceled)
        val second = WorkbookWire.read(stream)
        assertEquals(2, second.id)
        assertEquals(-1, stream.read())
        latestScale = viewport.scale
        val decoded = requireNotNull(WorkbookWire.decodeRaster(second, viewport, signal, admission))
        try { assertEquals(Color.MAGENTA, decoded.bitmap.getPixel(3, 4)) }
        finally { decoded.bitmap.recycle() }

        val cancelled = CancellationSignal()
        val cancelledAdmission = SheetRenderAdmission(emptySet<Unit>()) { cancelled.cancel(); true }
        assertThrows(OperationCanceledException::class.java) {
            WorkbookWire.decodeRaster(first, viewport, cancelled, cancelledAdmission, unexpectedDecode)
        }
    }

    @Test fun supersededOptionalReplySkipsDecodeButPreservesUsefulFollowingPixels() {
        val viewport = SheetViewport(3, 12.0, 24.0, 2.0, 8, 8)
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val png = try {
            bitmap.eraseColor(Color.MAGENTA)
            ByteArrayOutputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                it.toByteArray()
            }
        } finally { bitmap.recycle() }
        val metadata = JSONObject().put("sheet", 3).put("x", 12.0).put("y", 24.0)
            .put("scale", 2.0).put("width", 8).put("height", 8).toString().toByteArray()
        val stream = ByteArrayInputStream(header(3, metadata.size, png.size) + metadata + png +
            header(3, metadata.size, png.size, id = 2) + metadata + png)
        val admission = SheetRenderAdmission(setOf("fringe"))
        val first = WorkbookWire.read(stream)
        admission.updateMissingVisible(setOf("new-visible"))
        val signal = CancellationSignal()
        val unexpectedDecode: (ByteArray) -> Bitmap? = { error("Superseded optional pixels must not decode") }
        assertNull(WorkbookWire.decodeRaster(first, viewport, signal, admission, unexpectedDecode))
        assertFalse(signal.isCanceled)
        assertThrows(OperationCanceledException::class.java) {
            WorkbookWire.decodeRaster(first, viewport, CancellationSignal().apply { cancel() }, admission, unexpectedDecode)
        }
        val second = WorkbookWire.read(stream)
        assertEquals(2, second.id)
        assertEquals(-1, stream.read())
        val useful = SheetRenderAdmission(setOf("visible"))
        useful.updateMissingVisible(setOf("visible", "other"))
        val decoded = requireNotNull(WorkbookWire.decodeRaster(second, viewport, signal, useful))
        try { assertEquals(Color.MAGENTA, decoded.bitmap.getPixel(3, 4)) }
        finally { decoded.bitmap.recycle() }
    }

    @Test fun coordinateEchoAllowsOnlyRoundingAndViewportBoundsIncludeDownsampling() {
        assertTrue(WorkbookWire.sameCoordinate(Math.nextUp(1e9), 1e9))
        assertFalse(WorkbookWire.sameCoordinate(1e9 + .01, 1e9))
        assertFalse(WorkbookWire.sameCoordinate(Double.NaN, 1.0))
        SheetViewport(7, 1e9, 0.0, .0625, 2800, 2800).checked()
        rejects { SheetViewport(7, 0.0, 0.0, .01, 100, 100).checked() }
        SheetViewport(7, 0.0, 0.0, 1.0, 2801, 100).checked()
        rejects { SheetViewport(7, 0.0, 0.0, 1.0, 4097, 100).checked() }
        rejects { SheetViewport(7, Double.POSITIVE_INFINITY, 0.0, 1.0, 100, 100).checked() }
    }
}
