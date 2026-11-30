package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.os.CancellationSignal
import android.os.Looper
import android.os.ParcelFileDescriptor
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
import kotlin.math.floor
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorksheetTileNativeParityTest {
    @Test fun stagedNativeParentsHaveExactOverlapAndTileCrops() {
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
        val output = File(directory, "tile-boundary-parity")
        require(output.mkdir() && output.canonicalFile == output) { "Parity output already exists or cannot be created" }
        val signal = CancellationSignal()
        val samples = JSONArray()
        val report = JSONObject().put("schema", 1).put("token", token).put("requestSha256", requestHash)
            .put("expectedInputSha256", inputHash).put("expectedAppSha256", appHash).put("samples", samples)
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
                require(column in 0 until sheet.columnCount && chartRow in 0 until sheet.rowCount && pictureRow in 0 until sheet.rowCount)
                for ((label, row) in listOf("origin" to 0, "chart" to chartRow, "picture" to pictureRow)) {
                    val x = if (label == "origin") 0.0 else (floor(geometry.columnEdge(column) / 512.0) * 512.0 - 512.0).coerceAtLeast(0.0)
                    val y = if (label == "origin") 0.0 else (floor(geometry.rowEdge(row) / 512.0) * 512.0).coerceAtLeast(0.0)
                    val a = SheetViewport(sheet.index, x, y, 1.0, 1080, 720).checked()
                    for ((axis, delta) in listOf("horizontal" to (512 to 0), "vertical" to (0 to 512))) {
                        val b = a.copy(x = a.x + delta.first, y = a.y + delta.second).checked()
                        val sample = JSONObject().put("label", label).put("axis", axis)
                            .put("aX", a.x).put("aY", a.y).put("bX", b.x).put("bY", b.y)
                            .put("objectX", geometry.columnEdge(column)).put("objectY", geometry.rowEdge(row))
                        samples.put(sample)
                        val rawA = session.renderSheet(a, ThemeSettings(ReadingMode.ORIGINAL), signal)
                        try {
                            val regionsA = session.sheetRasterRegions(a, signal)?.toList()
                            val rawB = session.renderSheet(b, ThemeSettings(ReadingMode.ORIGINAL), signal)
                            try {
                                val regionsB = session.sheetRasterRegions(b, signal)?.toList()
                                val autoA = BitmapTheme.apply(rawA, ThemeSettings(ReadingMode.ADAPTIVE, ImageTreatment.AUTO), signal,
                                    regionsA)
                                try {
                                    val autoB = BitmapTheme.apply(rawB, ThemeSettings(ReadingMode.ADAPTIVE, ImageTreatment.AUTO), signal,
                                        regionsB)
                                    try {
                                        sample.put("originalMismatchPixels", overlap(rawA, rawB, delta.first, delta.second))
                                            .put("adaptiveMismatchPixels", overlap(autoA, autoB, delta.first, delta.second))
                                            .put("aCropMismatchPixels", checkCrops(autoA))
                                            .put("bCropMismatchPixels", checkCrops(autoB))
                                        for ((suffix, bitmap) in listOf("a-original" to rawA, "b-original" to rawB,
                                            "a-adaptive" to autoA, "b-adaptive" to autoB)) {
                                            val file = File(output, "$label-$axis-$suffix.png")
                                            file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                                            sample.put("$suffix-pngSha256", hashFile(file, 12582912L))
                                        }
                                    } finally { if (autoB !== rawB) autoB.recycle() }
                                } finally { if (autoA !== rawA) autoA.recycle() }
                            } finally { rawB.recycle() }
                        } finally { rawA.recycle() }
                    }
                }
                check(session.info.pageCount == 0)
            }
            check(hashFile(input, 134217728L) == inputHash && hashBytes(requestFile.readBytes()) == requestHash)
            report.put("preservedInputSha256", inputHash).put("preservedRequestSha256", requestHash)
            val mismatches = (0 until samples.length()).sumOf { index ->
                val sample = samples.getJSONObject(index)
                sample.getLong("originalMismatchPixels") + sample.getLong("adaptiveMismatchPixels") +
                    sample.getLong("aCropMismatchPixels") + sample.getLong("bCropMismatchPixels")
            }
            check(mismatches == 0L) { "Native overlap or crop pixels differ: $mismatches" }
            report.put("status", "passed")
        } catch (error: Throwable) {
            failure = error
            report.put("status", "failed").put("errorClass", error.javaClass.name).put("error", error.message.orEmpty().take(2048))
        } finally {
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

    private fun overlap(a: Bitmap, b: Bitmap, dx: Int, dy: Int): Long {
        val width = a.width - dx
        val height = a.height - dy
        require(width > 0 && height > 0 && a.width == b.width && a.height == b.height)
        val left = IntArray(width)
        val right = IntArray(width)
        var mismatches = 0L
        for (y in 0 until height) {
            a.getPixels(left, 0, width, dx, y + dy, width, 1)
            b.getPixels(right, 0, width, 0, y, width, 1)
            for (x in 0 until width) if (left[x] != right[x]) mismatches++
        }
        return mismatches
    }

    // Independently checks integer cropping; the candidate splitter has its own Android test.
    private fun checkCrops(bitmap: Bitmap): Long {
        val crop = Bitmap.createBitmap(bitmap, 0, 0, 512, 512)
        try {
            val expected = IntArray(512)
            val actual = IntArray(512)
            var mismatches = 0L
            for (y in 0 until 512) {
                bitmap.getPixels(expected, 0, 512, 0, y, 512, 1)
                crop.getPixels(actual, 0, 512, 0, y, 512, 1)
                for (x in 0 until 512) if (expected[x] != actual[x]) mismatches++
            }
            return mismatches
        } finally { if (crop !== bitmap) crop.recycle() }
    }

    private fun hashBytes(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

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
