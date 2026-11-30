package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.CancellationSignal
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.engine.DocumentEngine
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.theme.BitmapTheme
import app.smallthingz.alldoc.theme.ImageTreatment
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.security.MessageDigest
import kotlin.math.ceil
import kotlin.math.floor
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith

/** Same-native-parent theme parity. The separate translated-native overlap oracle is unchanged. */
@RunWith(AndroidJUnit4::class)
class WorksheetThemeRoiPrototypeNativeTest {
    @Test fun denseWorkbookAdmittedThemeCropsEqualWholeNativeParents() {
        check(Looper.myLooper() != Looper.getMainLooper())
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val token = requireNotNull(args.getString("sheetRenderToken"))
        val requestHash = requireNotNull(args.getString("sheetRenderRequestSha256"))
        require(token.matches(Regex("[a-f0-9]{32}")) && requestHash.matches(Regex("[a-f0-9]{64}")))
        val directory = File(instrumentation.targetContext.cacheDir.canonicalFile, "sheet-render/$token")
        require(directory.isDirectory && directory.canonicalFile == directory)
        val input = File(directory, "input.bin")
        val requestFile = File(directory, "request.json")
        require(input.isFile && input.canonicalFile == input && input.length() in 1..134217728L)
        require(requestFile.isFile && requestFile.canonicalFile == requestFile && requestFile.length() in 1..8192)
        val requestBytes = requestFile.readBytes()
        require(hashBytes(requestBytes) == requestHash)
        val request = JSONObject(String(requestBytes, Charsets.UTF_8))
        require(request.getInt("schema") == 1)
        val inputHash = request.getString("inputSha256")
        val appHash = request.getString("appSha256")
        require(inputHash.matches(Regex("[a-f0-9]{64}")) && appHash.matches(Regex("[a-f0-9]{64}")))
        val name = request.getString("displayName")
        require(name.length in 1..256 && '/' !in name && '\\' !in name)
        require(request.optInt("width", 1080) == 1080 && request.optInt("height", 720) == 720)
        val output = File(directory, "tile-theme-roi-native")
        require(output.mkdir() && output.canonicalFile == output) { "ROI output already exists or cannot be created" }
        val signal = CancellationSignal()
        val samples = JSONArray()
        var pngEvidenceBytes = 0L
        val report = JSONObject().put("schema", 1).put("token", token).put("requestSha256", requestHash)
            .put("expectedInputSha256", inputHash).put("expectedAppSha256", appHash).put("samples", samples)
            .put("timingLimits", "One raw render per parent; theme order alternates. Hashing warms file cache. No cold/thermal/CPU conditioning or repeated samples; elapsed nanoseconds are descriptive, not a speedup claim.")
            .put("oracleScope", "Same raw parent and raster hints. Translated native overlap parity remains a separate strict test.")
        var failure: Throwable? = null
        try {
            val context = instrumentation.targetContext
            report.put("inputSha256", hashFile(input, 134217728L))
                .put("appSha256", hashFile(File(context.applicationInfo.sourceDir), 268435456L))
                .put("testApkSha256", hashFile(File(instrumentation.context.applicationInfo.sourceDir), 268435456L))
            check(report.getString("inputSha256") == inputHash && report.getString("appSha256") == appHash)
            DocumentEngine.open(context, ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY), name,
                request.optString("mimeType", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"), signal).use { session ->
                check(session.info.supportsSheets && session.info.pageCount == 0 && session.info.fidelity == "VISUAL_BEST_EFFORT")
                check(session.info.warnings.none { it.startsWith("Original-layout view unavailable:") })
                val workbook = requireNotNull(session.workbook(signal))
                val sheet = workbook.sheets.firstOrNull { it.index == workbook.activeSheet } ?: workbook.sheets.first()
                val geometry = requireNotNull(session.sheetGeometry(sheet.index, signal))
                val column = request.optInt("chartColumn", 13)
                val chartRow = request.optInt("chartRow", 3)
                val pictureRow = request.optInt("pictureRow", 45)
                val chartWidth = request.optDouble("chartWidth", 756.0)
                val chartHeight = request.optDouble("chartHeight", 416.0)
                val pictureWidth = request.optDouble("pictureWidth", 1400.0)
                val pictureHeight = request.optDouble("pictureHeight", 800.0)
                require(column in 0 until sheet.columnCount && chartRow in 0 until sheet.rowCount && pictureRow in 0 until sheet.rowCount)
                require(listOf(chartWidth, chartHeight, pictureWidth, pictureHeight).all { it.isFinite() && it > 0.0 })
                val settings = ThemeSettings(ReadingMode.ADAPTIVE, ImageTreatment.AUTO)
                for ((index, pair) in listOf("origin" to 0, "chart" to chartRow, "picture" to pictureRow).withIndex()) {
                    val (label, row) = pair
                    val x = if (label == "origin") 0.0 else (floor(geometry.columnEdge(column) / 512.0) * 512.0 - 512.0).coerceAtLeast(0.0)
                    val y = if (label == "origin") 0.0 else (floor(geometry.rowEdge(row) / 512.0) * 512.0).coerceAtLeast(0.0)
                    val parent = SheetViewport(sheet.index, x, y, 1.0, 1080, 720).checked()
                    val admitted = Rect(if (index == 0) 0 else 512, 0, if (index == 0) 512 else 1024, 512)
                    val sample = JSONObject().put("label", label).put("sheet", sheet.index)
                        .put("x", x).put("y", y).put("scale", parent.scale)
                        .put("parentPixels", parent.width.toLong() * parent.height)
                        .put("admittedPixels", admitted.width().toLong() * admitted.height())
                        .put("admitted", JSONArray(listOf(admitted.left, admitted.top, admitted.right, admitted.bottom)))
                    samples.put(sample)
                    val renderStart = SystemClock.elapsedRealtimeNanos()
                    val raw = session.renderSheet(parent, ThemeSettings(ReadingMode.ORIGINAL), signal)
                    try {
                        sample.put("renderNanos", SystemClock.elapsedRealtimeNanos() - renderStart)
                        check(raw.width == parent.width && raw.height == parent.height && !raw.isRecycled)
                        val regions = session.sheetRasterRegions(parent, signal)?.toList()
                        sample.put("rasterRegionCount", regions?.size ?: JSONObject.NULL)
                        if (label == "chart" || label == "picture") {
                            val picture = label == "picture"
                            val presence = objectPresence(raw, parent, geometry.columnEdge(column),
                                geometry.rowEdge(if (picture) pictureRow else chartRow),
                                if (picture) pictureWidth else chartWidth,
                                if (picture) pictureHeight else chartHeight, signal)
                            sample.put("objectPresence", presence)
                            check(presence.getInt("chromaticSamples") >= 8) { "Expected colored $label content is missing" }
                            if (picture) check(!regions.isNullOrEmpty()) { "Expected picture raster bounds are missing" }
                        }
                        val generation = raw.generationId
                        var full: Bitmap? = null
                        var roi: Bitmap? = null
                        fun fullTheme() {
                            val start = SystemClock.elapsedRealtimeNanos()
                            full = BitmapTheme.apply(raw, settings, signal, regions)
                            sample.put("fullThemeNanos", SystemClock.elapsedRealtimeNanos() - start)
                        }
                        fun roiTheme() {
                            val start = SystemClock.elapsedRealtimeNanos()
                            roi = BitmapTheme.applyAdmitted(raw, settings, signal, regions, listOf(admitted))
                            sample.put("roiThemeNanos", SystemClock.elapsedRealtimeNanos() - start)
                        }
                        try {
                            if (index % 2 == 0) { sample.put("themeOrder", "full-then-roi"); fullTheme(); roiTheme() }
                            else { sample.put("themeOrder", "roi-then-full"); roiTheme(); fullTheme() }
                            val mismatch = cropMismatch(requireNotNull(full), requireNotNull(roi), admitted)
                            sample.put("admittedMismatchPixels", mismatch)
                            fun recordPng(key: String, bitmap: Bitmap, filename: String) {
                                val (sha, bytes) = savePng(bitmap, File(output, filename))
                                sample.put("${key}PngSha256", sha).put("${key}PngBytes", bytes)
                                pngEvidenceBytes += bytes
                            }
                            recordPng("rawParent", raw, "$label-raw-parent.png")
                            recordPng("fullParent", requireNotNull(full), "$label-full-themed-parent.png")
                            val fullCrop = Bitmap.createBitmap(requireNotNull(full), admitted.left, admitted.top,
                                admitted.width(), admitted.height())
                            try {
                                recordPng("fullAdmittedCrop", fullCrop, "$label-full-admitted-crop.png")
                            } finally { if (fullCrop !== full) fullCrop.recycle() }
                            val prototypeCrop = Bitmap.createBitmap(requireNotNull(roi), admitted.left, admitted.top,
                                admitted.width(), admitted.height())
                            try {
                                recordPng("prototypeAdmittedCrop", prototypeCrop, "$label-prototype-admitted-crop.png")
                            } finally { if (prototypeCrop !== roi) prototypeCrop.recycle() }
                            check(mismatch == 0L) { "Native parent admitted theme crop differs: $label $mismatch" }
                            check(!raw.isRecycled && raw.generationId == generation) { "Original native parent changed during theming" }
                        } finally {
                            full?.let { if (it !== raw) it.recycle() }
                            roi?.let { if (it !== raw) it.recycle() }
                        }
                    } finally { raw.recycle() }
                }
                check(session.info.pageCount == 0)
            }
            check(hashFile(input, 134217728L) == inputHash && hashBytes(requestFile.readBytes()) == requestHash)
            report.put("preservedInputSha256", inputHash).put("preservedRequestSha256", requestHash)
                .put("status", "passed")
        } catch (error: Throwable) {
            failure = error
            report.put("status", "failed").put("errorClass", error.javaClass.name)
                .put("error", error.message.orEmpty().take(2048))
        } finally {
            report.put("pngEvidenceBytes", pngEvidenceBytes)
            runCatching { report.put("finalInputSha256", hashFile(input, 134217728L)) }
            runCatching { report.put("finalRequestSha256", hashBytes(requestFile.readBytes())) }
            val bytes = report.toString(2).toByteArray(Charsets.UTF_8)
            check(bytes.size <= 65536)
            val temp = File(output, "report.json.part")
            temp.writeBytes(bytes)
            check(temp.renameTo(File(output, "report.json")))
        }
        failure?.let { throw it }
    }

    private fun cropMismatch(full: Bitmap, roi: Bitmap, rect: Rect): Long {
        require(full.width == roi.width && full.height == roi.height)
        val expected = IntArray(rect.width())
        val actual = IntArray(rect.width())
        var mismatches = 0L
        for (y in rect.top until rect.bottom) {
            full.getPixels(expected, 0, rect.width(), rect.left, y, rect.width(), 1)
            roi.getPixels(actual, 0, rect.width(), rect.left, y, rect.width(), 1)
            for (x in expected.indices) if (expected[x] != actual[x]) mismatches++
        }
        return mismatches
    }

    // Fixture-specific presence check from the existing sheet qualification; not a visual-fidelity oracle.
    private fun objectPresence(bitmap: Bitmap, viewport: SheetViewport, objectX: Double, objectY: Double,
        objectWidth: Double, objectHeight: Double, signal: CancellationSignal): JSONObject {
        val left = ceil((objectX - viewport.x + 16) * viewport.scale).toInt().coerceIn(0, bitmap.width)
        val top = ceil((objectY - viewport.y + 16) * viewport.scale).toInt().coerceIn(0, bitmap.height)
        val right = floor((objectX + objectWidth - viewport.x - 16) * viewport.scale).toInt().coerceIn(0, bitmap.width)
        val bottom = floor((objectY + objectHeight - viewport.y - 16) * viewport.scale).toInt().coerceIn(0, bitmap.height)
        require(right > left && bottom > top) { "Object interior is outside the requested viewport" }
        val row = IntArray(right - left)
        var samples = 0
        var chromatic = 0
        for (y in top until bottom step 4) {
            signal.throwIfCanceled()
            bitmap.getPixels(row, 0, row.size, left, y, row.size, 1)
            for (x in row.indices step 4) {
                val color = row[x]
                val red = color ushr 16 and 255
                val green = color ushr 8 and 255
                val blue = color and 255
                val maximum = maxOf(red, green, blue)
                if (color ushr 24 >= 128 && maximum >= 48 && maximum - minOf(red, green, blue) >= 24) chromatic++
                samples++
            }
        }
        return JSONObject().put("left", left).put("top", top).put("right", right).put("bottom", bottom)
            .put("sampleStep", 4).put("sampleCount", samples).put("chromaticSamples", chromatic)
            .put("minimumChromaticSamples", 8).put("minimumAlpha", 128).put("minimumChannelMaximum", 48)
            .put("minimumChannelSpread", 24)
    }

    private fun hashBytes(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun savePng(bitmap: Bitmap, file: File): Pair<String, Long> {
        val part = File(file.parentFile, "${file.name}.part")
        require(!file.exists() && !part.exists())
        part.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        val bytes = part.length()
        check(bytes > 0L)
        check(part.renameTo(file))
        val sha = hashFile(file, bytes)
        check(file.length() == bytes)
        val verifiedSha = hashFile(file, bytes)
        check(file.length() == bytes && verifiedSha == sha) { "PNG evidence changed after close" }
        return sha to bytes
    }
    private fun hashFile(file: File, limit: Long): String {
        require(file.isFile && file.length() in 1..limit)
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(65536)
            var total = 0L
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                require(total <= limit)
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}
