package app.smallthingz.alldoc.render

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.CancellationSignal
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.engine.DocumentEngine
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.pdf.PdfDocument
import app.smallthingz.alldoc.theme.BitmapTheme
import app.smallthingz.alldoc.theme.ImageTreatment
import app.smallthingz.alldoc.theme.RasterRegion
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.io.FileOutputStream
import java.io.DataInputStream
import java.security.MessageDigest
import kotlin.math.floor
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorksheetRasterTraceTest {
    private data class Spec(val key: String, val viewport: SheetViewport, val target: JSONObject?)
    private data class Pixels(val original: String, val adaptive: String, val regions: String)
    private data class RunBinding(val glyphs: Int, val bold: Boolean, var filled: Boolean = false, var boldPaths: Int = 0) {
        fun complete(): Boolean = filled && (!bold || boldPaths == glyphs)
    }

    @Test fun stagedTracePreservesPixelsAndBindsSubmittedInputs() {
        check(Looper.myLooper() != Looper.getMainLooper())
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val args = InstrumentationRegistry.getArguments()
        val token = requireNotNull(args.getString("sheetRasterTraceToken"))
        val requestHash = requireNotNull(args.getString("sheetRasterTraceRequestSha256"))
        require(token.matches(Regex("[a-f0-9]{32}")) && requestHash.matches(Regex("[a-f0-9]{64}")))
        val directory = File(context.cacheDir.canonicalFile, "sheet-render/$token")
        require(directory.isDirectory && directory.canonicalFile == directory)
        val input = File(directory, "input.bin")
        val requestFile = File(directory, "request.json")
        require(input.isFile && input.canonicalFile == input && input.length() == 508986L)
        val requestLength = requestFile.length()
        require(requestFile.isFile && requestFile.canonicalFile == requestFile && requestLength in 1..8192)
        val requestBytes = ByteArray(requestLength.toInt())
        DataInputStream(requestFile.inputStream()).use { stream ->
            stream.readFully(requestBytes)
            check(stream.read() == -1) { "Request grew during admission" }
        }
        require(hashBytes(requestBytes) == requestHash)
        val request = JSONObject(String(requestBytes, Charsets.UTF_8))
        require(request.getInt("schema") == 1 && request.getString("inputSha256") == INPUT_HASH)
        val name = request.getString("displayName")
        require(name.length in 1..256 && '/' !in name && '\\' !in name)
        val nativeDirectory = File(context.applicationInfo.nativeLibraryDir).canonicalFile
        val native = File(nativeDirectory, "liballrender.so")
        val launcher = File(nativeDirectory, "liballrun.so")
        val identities = linkedMapOf(
            "inputSha256" to input,
            "appSha256" to File(context.applicationInfo.sourceDir),
            "testApkSha256" to File(instrumentation.context.applicationInfo.sourceDir),
            "nativeSha256" to native,
            "launcherSha256" to launcher,
        )
        for ((key, file) in identities) require(request.getString(key).matches(Regex("[a-f0-9]{64}")) &&
            file.isFile && file.canonicalFile == file && hashFile(file) == request.getString(key)) { "Identity mismatch: $key" }
        val output = ownedDirectory(directory, "raster-diagnostic")
        val phases = JSONObject()
        val report = JSONObject().put("schemaVersion", 1).put("token", token).put("requestSha256", requestHash)
            .put("identities", JSONObject(identities.mapValues { request.getString(it.key) }))
            .put("phases", phases).put("historicalRegions", "unavailable-not-retained")
            .put("historicalPixels", "unbound").put("productionQualified", false)
        val specs = mutableListOf<Spec>()
        val baseline = linkedMapOf<String, Pixels>()
        var failure: Throwable? = null
        try {
            // PDF exports keep their first module; bind ordinary storage before scoped admission.
            PdfDocument.configure(context)
            val isolatedCache = ownedDirectory(output, "document-cache")
            val isolated = object : ContextWrapper(context) {
                override fun getApplicationContext(): Context = this
                override fun getCacheDir(): File = isolatedCache
                override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                    error("Diagnostic document admission must not access persisted preferences")
                override fun getDatabasePath(name: String): File =
                    error("Diagnostic document admission must not access persisted databases")
            }
            val signal = CancellationSignal()
            val ordinary = JSONArray().also { phases.put("production", it) }
            DocumentEngine.open(isolated, ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY), name,
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", signal).use { session ->
                check(session.info.supportsSheets && session.info.pageCount == 0 && session.info.fidelity == "VISUAL_BEST_EFFORT")
                check(session.info.warnings.none { it.startsWith("Original-layout view unavailable:") })
                val workbook = requireNotNull(session.workbook(signal))
                val sheet = workbook.sheets.first { it.index == workbook.activeSheet }
                val geometry = requireNotNull(session.sheetGeometry(sheet.index, signal))
                for ((label, row) in listOf("origin" to 0, "chart" to 3, "picture" to 45)) {
                    val x = if (label == "origin") 0.0 else (floor(geometry.columnEdge(13) / 512.0) * 512.0 - 512.0).coerceAtLeast(0.0)
                    val y = if (label == "origin") 0.0 else floor(geometry.rowEdge(row) / 512.0) * 512.0
                    for ((axis, delta) in listOf("horizontal" to (512 to 0), "vertical" to (0 to 512))) {
                        for ((parent, offset) in listOf("a" to (0 to 0), "b" to delta)) {
                            val target = when {
                                axis == "horizontal" && label == "origin" -> JSONObject().put("kind", "heading").put("x", 579.0).put("y", 43.0)
                                axis == "horizontal" && label == "picture" -> JSONObject().put("kind", "trend-series").put("x", 1578.0).put("y", 782.0)
                                else -> null
                            }
                            val spec = Spec("$label-$axis-$parent", SheetViewport(sheet.index, x + offset.first,
                                y + offset.second, 1.0, 1080, 720).checked(), target)
                            specs.add(spec)
                            val image = session.renderSheet(spec.viewport, ThemeSettings(ReadingMode.ORIGINAL), signal)
                            try {
                                baseline[spec.key] = record(spec, image, session.sheetRasterRegions(spec.viewport, signal)?.toList(),
                                    ordinary, signal, null)
                            } finally { image.recycle() }
                        }
                    }
                }
            }
            check(specs.size == 12 && specs.count { it.target != null } == 4)
            for (trace in listOf(false, true)) runPhase(trace, specs, baseline, phases, output, input, native, launcher)
            compareHistorical(request, specs, baseline, report)
            report.put("strictParity", strictParity(output))
            report.put("status", "diagnostic-inputs-captured")
        } catch (error: Throwable) {
            failure = error
            report.put("status", "failed").put("errorClass", error.javaClass.name).put("error", error.stackTraceToString())
        } finally {
            try { DocRenderCore.configure(context) }
            catch (restore: Throwable) {
                if (failure == null) failure = restore else failure?.addSuppressed(restore)
                report.put("status", "failed").put("moduleRestoreError", restore.stackTraceToString())
            }
            try {
                val final = JSONObject()
                for ((key, file) in identities) {
                    val actual = hashFile(file)
                    final.put(key, actual)
                    check(actual == request.getString(key)) { "Final identity mismatch: $key" }
                }
                require(requestFile.isFile && requestFile.canonicalFile == requestFile &&
                    requestFile.length() == requestBytes.size.toLong() && requestFile.length() in 1..8192)
                check(hashFile(requestFile, requestBytes.size.toLong()) == requestHash)
                report.put("finalIdentities", final).put("finalRequestSha256", requestHash)
            } catch (guard: Throwable) {
                if (failure == null) failure = guard else failure?.addSuppressed(guard)
                report.put("status", "failed").put("finalGuardError", guard.stackTraceToString())
            }
            try {
                val bytes = report.toString(2).toByteArray(Charsets.UTF_8)
                check(bytes.size <= 512 * 1024) { "Diagnostic report exceeds the existing metadata limit" }
                createOnly(File(output, "report.json")) { it.write(bytes) }
            } catch (writeFailure: Throwable) {
                if (failure == null) failure = writeFailure else failure?.addSuppressed(writeFailure)
            }
        }
        failure?.let { throw it }
    }

    private fun runPhase(trace: Boolean, specs: List<Spec>, baseline: Map<String, Pixels>, phases: JSONObject,
        output: File, input: File, native: File, launcher: File) {
        val phase = if (trace) "trace-on" else "trace-off"
        val entries = JSONArray().also { phases.put(phase, it) }
        val scratch = ownedDirectory(output, "$phase-scratch")
        val signal = CancellationSignal()
        val worker = WorksheetRasterTraceProcess(RenderProcess.Module(native, launcher, scratch), input, signal)
        var failure: Throwable? = null
        try {
            worker.use {
                for (spec in specs) {
                    val image = worker.render(spec.viewport, if (trace) spec.target else null)
                    try {
                        // Write the native metadata before eligibility assertions so failed traces survive.
                        val diagnostic = image.metadata.optJSONObject("diagnostic")
                        if (diagnostic != null) {
                            val bytes = image.metadata.toString().toByteArray(Charsets.UTF_8)
                            check(bytes.size <= 512 * 1024)
                            createOnly(File(output, "${spec.key}-diagnostic.json")) { it.write(bytes) }
                        }
                        val pixels = record(spec, image.bitmap, image.regions, entries, signal, if (trace) output else null)
                        val expected = requireNotNull(baseline[spec.key])
                        check(pixels == expected) { "$phase pixels or regions differ from production at ${spec.key}" }
                        if (trace && spec.target != null) {
                            val value = requireNotNull(diagnostic)
                            check(value.getBoolean("enabled") && value.getString("status") == "captured" &&
                                value.getBoolean("complete") && !value.getBoolean("overflow")) {
                                "Selected diagnostic is ineligible at ${spec.key}: ${value.optString("status")}" }
                            check(value.getJSONArray("events").length() > 0)
                            validateSelectedInputs(value, spec.target.getString("kind"))
                        }
                    } finally { image.bitmap.recycle() }
                }
            }
        } catch (error: Throwable) { failure = error; throw error }
        finally {
            phases.put("$phase-process", JSONObject().put("exitCode", worker.exitCode ?: JSONObject.NULL)
                .put("retired", worker.exitCode != null).put("outcome", if (failure == null) "completed" else "failed"))
        }
    }

    private fun record(spec: Spec, bitmap: Bitmap, regions: List<RasterRegion>?, entries: JSONArray,
        signal: CancellationSignal, output: File?): Pixels {
        check(bitmap.width == 1080 && bitmap.height == 720)
        val regionBits = regions?.let { values -> JSONArray().apply {
            for (r in values) put(JSONArray(listOf(r.left, r.top, r.right, r.bottom).map {
                it.toRawBits().toUInt().toString(16).padStart(8, '0')
            }))
        }.toString() } ?: "null"
        val adaptive = BitmapTheme.apply(bitmap, ThemeSettings(ReadingMode.ADAPTIVE, ImageTreatment.AUTO), signal, regions)
        try {
            val result = Pixels(pixelHash(bitmap), pixelHash(adaptive), regionBits)
            val item = JSONObject().put("key", spec.key).put("sheet", spec.viewport.sheet)
                .put("x", spec.viewport.x).put("y", spec.viewport.y).put("scale", spec.viewport.scale)
                .put("originalRgbaSha256", result.original).put("adaptiveRgbaSha256", result.adaptive)
                .put("rasterRegionFloatBits", if (regions == null) JSONObject.NULL else JSONArray(regionBits))
            entries.put(item)
            if (output != null) for ((suffix, image) in listOf("original" to bitmap, "adaptive" to adaptive)) {
                val file = File(output, "${spec.key}-$suffix.png")
                createOnly(file) { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                item.put("${suffix}PngSha256", hashFile(file)).put("${suffix}PngBytes", file.length())
            }
            return result
        } finally { if (adaptive !== bitmap) adaptive.recycle() }
    }

    private fun validateSelectedInputs(value: JSONObject, kind: String) {
        check(!value.getBoolean("fullSceneComplete")) { "Selected capture cannot claim a complete scene" }
        val pending = value.getJSONObject("pending")
        for (key in listOf("lines", "textDraws", "glyphRuns", "boldPaths")) check(pending.getLong(key) == 0L)
        val counts = value.getJSONObject("counts")
        check(counts.optLong(if (kind == "heading") "selectedTextDraws" else "selectedLines", 0) > 0)
        val fonts = value.getJSONArray("fonts")
        if (kind == "heading") check(fonts.length() > 0 && counts.optLong("glyphRuns", 0) > 0)
        val ids = mutableSetOf<Long>()
        for (i in 0 until fonts.length()) {
            val font = fonts.getJSONObject(i)
            check(ids.add(font.getLong("id")))
            check(font.getString("sha256").matches(Regex("[a-f0-9]{64}")))
            check(font.getLong("bytes") > 0 && font.getLong("index") in 0..0xffff_ffffL)
            check(font.getString("weight").matches(Regex("[a-f0-9]{8}")))
            for (key in listOf("upem", "ascent", "descent")) check(font.getString(key).matches(Regex("[a-f0-9]{16}")))
            val axes = font.getJSONArray("userAxes")
            for (a in 0 until axes.length()) {
                val axis = axes.getJSONObject(a)
                check(axis.getString("value").matches(Regex("[a-f0-9]{8}")))
                val tag = axis.getJSONArray("tag")
                check(tag.length() == 4)
                for (t in 0 until tag.length()) check(tag.getInt(t) in 0..255)
            }
        }
        val events = value.getJSONArray("events")
        var runs = 0L
        var results = 0L
        var lines = 0L
        var strokes = 0L
        var boldPaths = 0L
        val bindings = linkedMapOf<Pair<Long, Long>, RunBinding>()
        val pendingLines = mutableSetOf<Long>()
        for (i in 0 until events.length()) {
            val event = events.getJSONObject(i)
            val eventKind = event.getString("kind")
            if (eventKind in setOf("text", "fill-rectangle", "line-primitive", "stroke", "bold-path"))
                validateClips(event.getJSONArray("clips"))
            when (eventKind) {
                "glyph-run" -> {
                    check(bindings.values.all { it.complete() } && pendingLines.isEmpty())
                    runs++
                    check(event.getLong("fontId") in ids && !event.getBoolean("hint") && !event.getBoolean("atlasCache"))
                    validateColor(event.getJSONArray("color"), 3)
                    check(event.getString("size").matches(Regex("[a-f0-9]{8}")))
                    val coordinates = event.getJSONArray("normalizedCoords")
                    for (c in 0 until coordinates.length()) check(coordinates.getInt(c) in -32768..32767)
                    val glyphs = event.getJSONArray("glyphs")
                    val key = event.getLong("draw") to event.getLong("run")
                    check(bindings.put(key, RunBinding(glyphs.length(), event.getBoolean("syntheticBold"))) == null)
                    for (g in 0 until glyphs.length()) {
                        val glyph = glyphs.getJSONObject(g)
                        check(glyph.getLong("id") in 0..0xffff_ffffL)
                        check(glyph.getString("x").matches(Regex("[a-f0-9]{8}")) &&
                            glyph.getString("y").matches(Regex("[a-f0-9]{8}")))
                    }
                    for (key in listOf("base", "skew")) {
                        val matrix = event.getJSONArray(key)
                        check(matrix.length() == 6)
                        for (m in 0 until matrix.length()) check(matrix.getString(m).matches(Regex("[a-f0-9]{16}")))
                    }
                }
                "glyph-result" -> {
                    results++
                    val binding = requireNotNull(bindings[event.getLong("draw") to event.getLong("run")])
                    check(!binding.filled && event.getBoolean("success"))
                    binding.filled = true
                }
                "bold-path" -> {
                    boldPaths++
                    val binding = requireNotNull(bindings[event.getLong("draw") to event.getLong("run")])
                    check(binding.bold && binding.filled && event.getInt("glyph") == binding.boldPaths &&
                        binding.boldPaths < binding.glyphs)
                    val path = event.getJSONArray("path")
                    validatePath(path)
                    check(event.has("transform") && event.has("stroke"))
                    if (event.getBoolean("empty")) check(path.length() == 0 && event.isNull("transform") && event.isNull("stroke"))
                    else {
                        check(path.length() > 0)
                        validateBits(event.getJSONArray("transform"), 16, 6)
                        validateStroke(event.getJSONObject("stroke"))
                    }
                    binding.boldPaths++
                }
                "line-primitive" -> {
                    lines++
                    check(bindings.values.all { it.complete() } && pendingLines.isEmpty())
                    check(pendingLines.add(event.getLong("draw")))
                    check(event.getLong("object") == 1L && event.getLong("primitive") >= 0L) {
                        "Expected a submitted line from the owned workbook's second chart" }
                    val points = event.getJSONArray("points")
                    val mapped = event.getJSONArray("mapped")
                    check(points.length() >= 2 && points.length() == mapped.length())
                    for (p in 0 until points.length()) {
                        validateBits(points.getJSONArray(p), 8, 2)
                        validateBits(mapped.getJSONArray(p), 8, 2)
                    }
                    validateBits(event.getJSONArray("xf"), 8, 3)
                    for (key in listOf("width", "computedWidth")) check(event.getString(key).matches(Regex("[a-f0-9]{8}")))
                    validateBits(event.getJSONArray("computedDash"), 8)
                    validateColor(event.getJSONArray("color"), 4)
                    validateColor(event.getJSONArray("computedColor"), 3)
                }
                "stroke" -> {
                    strokes++
                    check(pendingLines.remove(event.getLong("draw")))
                    val path = event.getJSONArray("path")
                    check(path.length() > 0)
                    validatePath(path)
                    validateBits(event.getJSONArray("transform"), 16, 6)
                    validateStroke(event.getJSONObject("stroke"))
                    validateColor(event.getJSONArray("color"), 3)
                }
                "start" -> {
                    check(i == 0 && event.getInt("width") == 1080 && event.getInt("height") == 720)
                    validateBits(event.getJSONArray("view"), 16, 6)
                    validateColor(event.getJSONArray("initialBackdrop"), 4)
                    check(event.getString("level").isNotEmpty())
                }
                "finish" -> check(i == events.length() - 1 && event.isNull("error"))
                "text" -> {
                    check(bindings.values.all { it.complete() } && pendingLines.isEmpty())
                    validateBits(event.getJSONArray("origin"), 8, 2)
                    check(event.getString("inputSize").matches(Regex("[a-f0-9]{8}")))
                }
                "fill-rectangle" -> {
                    check(bindings.values.all { it.complete() } && pendingLines.isEmpty())
                    validateBits(event.getJSONArray("rect"), 16, 4)
                    validateBits(event.getJSONArray("transform"), 16, 6)
                    validateColor(event.getJSONArray("color"), 3)
                }
                else -> error("Unknown diagnostic event schema")
            }
        }
        check(events.getJSONObject(0).getString("kind") == "start" &&
            events.getJSONObject(events.length() - 1).getString("kind") == "finish")
        check(bindings.values.all { it.complete() } && pendingLines.isEmpty())
        check(runs == counts.optLong("glyphRuns", 0) && results == runs &&
            boldPaths == counts.optLong("boldPaths", 0) && lines == counts.optLong("selectedLines", 0) &&
            strokes == lines && strokes == counts.optLong("selectedStrokes", 0))
    }

    private fun validateBits(values: JSONArray, digits: Int, count: Int = values.length()) {
        check(values.length() == count)
        val pattern = Regex("[a-f0-9]{$digits}")
        for (i in 0 until values.length()) check(values.getString(i).matches(pattern))
    }

    private fun validateColor(values: JSONArray, count: Int) {
        check(values.length() == count)
        for (i in 0 until values.length()) check(values.getInt(i) in 0..255)
    }

    private fun validatePath(path: JSONArray) {
        for (i in 0 until path.length()) {
            val element = path.getJSONArray(i)
            val coordinates = when (element.getString(0)) { "M", "L" -> 2; "Q" -> 4; "C" -> 6; "Z" -> 0
                else -> error("Unknown diagnostic path operation") }
            check(element.length() == coordinates + 1)
            if (i == 0) check(element.getString(0) == "M")
            for (c in 1 until element.length()) check(element.getString(c).matches(Regex("[a-f0-9]{16}")))
        }
    }

    private fun validateStroke(stroke: JSONObject) {
        for (key in listOf("width", "miterLimit", "dashOffset")) check(stroke.getString(key).matches(Regex("[a-f0-9]{16}")))
        check(stroke.getString("join") in setOf("Miter", "Round", "Bevel"))
        for (key in listOf("startCap", "endCap")) check(stroke.getString(key) in setOf("Butt", "Square", "Round"))
        validateBits(stroke.getJSONArray("dashPattern"), 16)
    }

    private fun validateClips(clips: JSONArray) {
        for (i in 0 until clips.length()) {
            val clip = clips.getJSONObject(i)
            check(clip.getInt("depth") == i + 1)
            validateBits(clip.getJSONArray("rect"), 16, 4)
            validateBits(clip.getJSONArray("transform"), 16, 6)
        }
    }

    private fun compareHistorical(request: JSONObject, specs: List<Spec>, baseline: Map<String, Pixels>, report: JSONObject) {
        val reference = request.optJSONObject("referencePixels") ?: return
        check(request.getString("referenceAppSha256") == REFERENCE_APP_HASH &&
            request.getString("referenceAnalysisSha256") == REFERENCE_ANALYSIS_HASH)
        check(reference.length() == 24)
        val mismatches = JSONArray()
        for (spec in specs) {
            val pixels = requireNotNull(baseline[spec.key])
            for ((suffix, actual) in listOf("original" to pixels.original, "adaptive" to pixels.adaptive)) {
                val key = "${spec.key}-$suffix.png"
                val expected = reference.getString(key)
                check(expected.matches(Regex("[a-f0-9]{64}")))
                if (actual != expected) mismatches.put(key)
            }
        }
        report.put("referenceAppSha256", REFERENCE_APP_HASH).put("referenceAnalysisSha256", REFERENCE_ANALYSIS_HASH)
            .put("historicalPixelMismatches", mismatches)
            .put("historicalPixels", if (mismatches.length() == 0) "matched-24-rgba-images" else "different-fresh-evidence-only")
        // A different fresh producer is still useful evidence, but cannot retroprove a42 geometry.
    }

    private fun strictParity(output: File): JSONObject {
        val samples = JSONArray()
        var total = 0L
        for (label in listOf("origin", "chart", "picture")) for (axis in listOf("horizontal", "vertical")) {
            for (mode in listOf("original", "adaptive")) {
                val a = requireNotNull(BitmapFactory.decodeFile(File(output, "$label-$axis-a-$mode.png").path))
                try {
                    val b = requireNotNull(BitmapFactory.decodeFile(File(output, "$label-$axis-b-$mode.png").path))
                    try {
                        val count = overlap(a, b, if (axis == "horizontal") 512 else 0, if (axis == "vertical") 512 else 0)
                        total += count
                        samples.put(JSONObject().put("label", label).put("axis", axis).put("mode", mode).put("mismatchPixels", count))
                    } finally { b.recycle() }
                } finally { a.recycle() }
            }
        }
        return JSONObject().put("samples", samples).put("mismatchPixels", total)
            .put("status", if (total == 0L) "zero-overlap-mismatches" else "failed-exact-overlap")
            .put("qualificationOracle", "WorksheetTileNativeParityTest.stagedNativeParentsHaveExactOverlapAndTileCrops remains unchanged")
    }

    private fun overlap(a: Bitmap, b: Bitmap, dx: Int, dy: Int): Long {
        check(a.width == b.width && a.height == b.height)
        val width = a.width - dx
        val height = a.height - dy
        check(width > 0 && height > 0)
        val left = IntArray(width)
        val right = IntArray(width)
        var count = 0L
        for (y in 0 until height) {
            a.getPixels(left, 0, width, dx, y + dy, width, 1)
            b.getPixels(right, 0, width, 0, y, width, 1)
            for (x in 0 until width) if (left[x] != right[x]) count++
        }
        return count
    }

    private fun pixelHash(bitmap: Bitmap): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val pixels = IntArray(bitmap.width)
        val bytes = ByteArray(bitmap.width * 4)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(pixels, 0, bitmap.width, 0, y, bitmap.width, 1)
            for (x in pixels.indices) {
                val pixel = pixels[x]
                bytes[x * 4] = (pixel ushr 16).toByte()
                bytes[x * 4 + 1] = (pixel ushr 8).toByte()
                bytes[x * 4 + 2] = pixel.toByte()
                bytes[x * 4 + 3] = (pixel ushr 24).toByte()
            }
            digest.update(bytes)
        }
        return digest.digest().hex()
    }

    private fun ownedDirectory(parent: File, name: String): File {
        require(parent.isDirectory && parent.canonicalFile == parent && name.isNotEmpty() && '/' !in name && '\\' !in name)
        return File(parent, name).also {
            check(it.mkdir() && it.canonicalFile == it) { "Owned output already exists or cannot be created: $name" }
        }
    }

    private fun createOnly(file: File, write: (FileOutputStream) -> Unit) {
        require(file.parentFile?.canonicalFile == file.parentFile && file.canonicalFile == file)
        val descriptor = Os.open(file.path, OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or
            OsConstants.O_NOFOLLOW, 0x180)
        FileOutputStream(descriptor).use { stream -> write(stream); stream.flush(); stream.fd.sync() }
        check(file.isFile && file.canonicalFile == file)
    }

    private fun hashFile(file: File, expectedBytes: Long = file.length()): String {
        require(expectedBytes > 0 && file.isFile && file.length() == expectedBytes && file.canonicalFile == file)
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(65536)
            var total = 0L
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                check(total <= expectedBytes) { "File grew while hashing" }
                digest.update(buffer, 0, count)
            }
            check(total == expectedBytes) { "File changed while hashing" }
        }
        check(file.isFile && file.canonicalFile == file && file.length() == expectedBytes)
        return digest.digest().hex()
    }

    private fun hashBytes(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).hex()
    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 255) }

    companion object {
        private const val INPUT_HASH = "b7c6eb6d76720aad79c84a38a9df001616744e37ad9cd205595e49f235362603"
        private const val REFERENCE_APP_HASH = "a42d45b91110df07bb4b31134ef884a578a6546bc2239607764ce6f01c62512e"
        private const val REFERENCE_ANALYSIS_HASH = "134e6d8a39d11c2a4d6d42243ef349a623146599b3229cdbce4506eb8ca5c644"
    }
}
