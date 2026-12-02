package app.smallthingz.alldoc.engine

import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.StringReader
import android.util.Xml
import app.smallthingz.alldoc.theme.ImageTreatment
import app.smallthingz.alldoc.theme.PixelTheme
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import app.smallthingz.alldoc.theme.treemapAdaptiveStroke
import com.caverock.androidsvg.SVG
import org.json.JSONObject
import java.security.MessageDigest
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import java.nio.charset.CodingErrorAction

/** One privately owned wire image. Every raster opens its own cursor and builds its own SVG tree. */
internal class DiagramSvgPayload private constructor(private val bytes: ByteArray, val utf16Units: Int,
    val mathViewport: MathViewport? = null, private val stockTreemap: Boolean = false,
    private val readerPaint: DiagramReaderPaint.Applied? = null) {
    private class TreemapRecipe(val paper: Boolean, val tint: Boolean) {
        val theme = PixelTheme(ThemeSettings(ReadingMode.ADAPTIVE, paper = paper, tint = tint))
        val replacements = HashMap<Int, Int>()
    }
    private var treemapRecipe: TreemapRecipe? = null
    val retentionCharge: Long get() = maxOf(bytes.size.toLong(), 2L * utf16Units) +
        (if (mathViewport != null) 48L else 0L) + (if (stockTreemap) 4096L else 0L) +
        (readerPaint?.bytes?.size?.toLong()?.times(2) ?: 0L)
    fun matchesSha256(digest: String) = digest.length == 64 && MessageDigest.getInstance("SHA-256").digest(bytes).toHexString() == digest

    fun openStream() = ByteArrayInputStream(bytes)

    val appliedReaderPaper: DiagramReaderPaper? get() = readerPaint?.request
    private fun painted(settings: ThemeSettings?) = readerPaint?.takeIf { it.request == DiagramReaderPaper.from(settings) }
    fun openRasterStream(settings: ThemeSettings?) = ByteArrayInputStream(painted(settings)?.bytes ?: bytes)
    fun rasterPaper(settings: ThemeSettings?): Int = painted(settings)?.request?.paper ?: -1

    /** Bind only after all geometry/viewport certificates have checked the original bytes. */
    fun withReaderPaint(value: JSONObject?, request: DiagramReaderPaper?, engine: String?, check: () -> Unit): DiagramSvgPayload {
        if (engine == null || mathViewport != null || stockTreemap) return this
        val applied = try { DiagramReaderPaint.apply(bytes, value, request, engine, check) }
            catch (_: OutOfMemoryError) { null } ?: return this
        return DiagramSvgPayload(bytes, utf16Units, mathViewport, stockTreemap, applied)
    }

    private fun rootHeader(limit: Int): String {
        val end = (0 until minOf(limit, bytes.size)).firstOrNull { bytes[it] == '>'.code.toByte() }
            ?: throw IOException("Missing math SVG root")
        return String(bytes, 0, end + 1, Charsets.US_ASCII)
    }

    /** Check the family of the same owned SVG bytes used for painting. */
    fun hasUsecaseRoot(): Boolean = try {
        val header = rootHeader(4096)
        if (!header.startsWith("<svg ")) false else {
            val parser = Xml.newPullParser().apply {
                setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
                setInput(StringReader(header))
            }
            parser.nextTag() == XmlPullParser.START_TAG && parser.name == "svg" &&
                parser.namespace == "http://www.w3.org/2000/svg" &&
                parser.getAttributeValue("", "id") == "usecase" &&
                parser.getAttributeValue("", "class") == "usecaseDiagram" &&
                parser.getAttributeValue("", "aria-roledescription") == "usecase"
        }
    } catch (_: IOException) {
        false
    } catch (_: XmlPullParserException) {
        false
    }

    /** This optional native capability belongs only to the exact owned vector bytes. */
    fun withStockTreemapStrokes(value: JSONObject?, check: () -> Unit): DiagramSvgPayload {
        if (value?.opt("version") != 1 || value.length() != 2 || mathViewport != null || !hasTreemapRoot()) return this
        val expected = (value.opt("svgSha256") as? String)?.takeIf {
            it.length == 64 && it.all { digit -> digit in '0'..'9' || digit in 'a'..'f' }
        } ?: return this
        val digest = MessageDigest.getInstance("SHA-256")
        for (offset in bytes.indices step 8192) {
            check()
            digest.update(bytes, offset, minOf(8192, bytes.size - offset))
        }
        if (digest.digest().toHexString() != expected) return this
        check()
        return DiagramSvgPayload(bytes, utf16Units, stockTreemap = true)
    }

    private fun hasTreemapRoot(): Boolean = try {
        val header = rootHeader(4096)
        if (!header.startsWith("<svg ")) false else {
            val parser = Xml.newPullParser().apply {
                setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
                setInput(StringReader(header))
            }
            parser.nextTag() == XmlPullParser.START_TAG && parser.name == "svg" &&
                parser.namespace == "http://www.w3.org/2000/svg" && parser.getAttributeValue("", "id") == "treemap" &&
                parser.getAttributeValue("", "aria-roledescription") == "treemap"
        }
    } catch (_: IOException) {
        false
    } catch (_: XmlPullParserException) {
        false
    }

    /** [document] is the fresh private SVG tree for this one draw. */
    @Synchronized fun applyStockTreemapStrokes(document: SVG, settings: ThemeSettings?, signal: android.os.CancellationSignal) {
        if (!stockTreemap || settings?.mode != ReadingMode.ADAPTIVE || settings.imageTreatment != ImageTreatment.AUTO) return
        val recipe = treemapRecipe?.takeIf { it.paper == settings.paper && it.tint == settings.tint }
            ?: TreemapRecipe(settings.paper, settings.tint).also { treemapRecipe = it }
        document.replaceStockTreemapLeafStrokes(signal::throwIfCanceled) { color ->
            recipe.replacements[color] ?: (treemapAdaptiveStroke(recipe.theme, color) ?: 0).also {
                if (recipe.replacements.size < 12) recipe.replacements[color] = it
            }
        }
    }

    // The native math encoder emits precisely this root for the measured, unmodified paths.
    // Check the original doubles before any Float conversion. Keep the proof on these bytes.
    fun bindMathViewport(geometry: DiagramTextGeometry, width: Double, height: Double,
        view: org.json.JSONArray): DiagramSvgPayload {
        fun number(i: Int) = (view.opt(i) as? Number)?.toDouble()
        if (geometry.order != DiagramTextGeometry.Order.MATH_ORDER || view.length() != 4 ||
            number(0)?.toRawBits() != 0L || number(1)?.toRawBits() != 0L ||
            number(2) != width || number(3) != height) throw IOException("Mismatched math viewport")
        val header = rootHeader(256)
        val match = MATH_ROOT.matchEntire(header) ?: throw IOException("Invalid math SVG root")
        if (match.groupValues[1].toDoubleOrNull() != width || match.groupValues[2].toDoubleOrNull() != height ||
            !width.toFloat().isFinite() || !height.toFloat().isFinite() || width.toFloat() <= 0f || height.toFloat() <= 0f)
            throw IOException("Mismatched math SVG dimensions")
        return DiagramSvgPayload(bytes, utf16Units, MathViewport(geometry, width, height))
    }

    fun bindFlowMathViewport(baseline: DiagramTextGeometry, geometry: DiagramTextGeometry, width: Double, height: Double,
        base: org.json.JSONArray, mixed: org.json.JSONArray): DiagramSvgPayload {
        if (geometry.classViewport?.geometry?.order != DiagramTextGeometry.Order.FLOW_MATH_ORDER)
            throw IOException("Invalid measured Flow owner")
        val matches = checkedFlowBox(width, height, base)
        val owner = if (matches(mixed)) geometry else baseline
        return DiagramSvgPayload(bytes, utf16Units, MathViewport(owner, width, height))
    }

    fun bindConfiguredFlow(geometry: DiagramTextGeometry, width: Double, height: Double, view: org.json.JSONArray): DiagramSvgPayload {
        checkedFlowBox(width, height, view)
        return DiagramSvgPayload(bytes, utf16Units, MathViewport(geometry, width, height, requiresCompleteCss = true))
    }

    private fun checkedFlowBox(width: Double, height: Double, base: org.json.JSONArray): (org.json.JSONArray) -> Boolean {
        val match = FLOW_ROOT.matchEntire(rootHeader(512)) ?: throw IOException("Invalid Flow SVG root")
        val values = listOf(3, 4, 2, 1).map { match.groupValues[it].toDouble() }
        fun matches(row: org.json.JSONArray) = row.length() == 4 && values.indices.all { i ->
            (row.opt(i) as? Number)?.toDouble()?.toRawBits() == values[i].toRawBits()
        }
        if (values.any { !it.toFloat().isFinite() } || values[2] != width || values[3] != height ||
            width <= 0.0 || height <= 0.0 || !matches(base)) throw IOException("Mismatched Flow viewport")
        return ::matches
    }

    internal class MathViewport(val geometry: DiagramTextGeometry, val width: Double, val height: Double,
        val requiresCompleteCss: Boolean = false)

    companion object {
        private const val DECIMAL = "[0-9]+(?:\\.[0-9]+)?"
        private val FLOW_ROOT = Regex("""<svg height="($DECIMAL)" id="merman" width="($DECIMAL)" xmlns="http://www\.w3\.org/2000/svg" xmlns:xlink="http://www\.w3\.org/1999/xlink" class="flowchart" style="max-width:${DECIMAL}px" viewBox="(-?[0-9]{1,6}) (-?[0-9]{1,6}) \2 \1" role="graphics-document document" aria-roledescription="flowchart-v2">""")
        private val MATH_ROOT = Regex("""<svg xmlns="http://www\.w3\.org/2000/svg" width="([0-9]+(?:\.[0-9]+)?)" height="([0-9]+(?:\.[0-9]+)?)" viewBox="0 0 \1 \2">""")
        fun fromString(svg: String) = DiagramSvgPayload(svg.toByteArray(Charsets.UTF_8), svg.length)

        fun read(file: File, maximumBytes: Int, maximumChars: Int, check: () -> Unit): DiagramSvgPayload {
            val bytes = readDiagramBytes(file, maximumBytes, check)
            var blank = true
            val units = decodeDiagramUtf8(bytes, maximumChars, check) { buffer, count ->
                if (blank) blank = (0 until count).all { buffer[it].isWhitespace() }
            }
            if (blank) throw IOException("Native diagram image is empty.")
            return DiagramSvgPayload(bytes, units)
        }
    }
}

internal fun readDiagramMetadata(file: File, maximum: Int, check: () -> Unit): String {
    val bytes = readDiagramBytes(file, maximum, check)
    val text = StringBuilder(minOf(bytes.size, 4096))
    decodeDiagramUtf8(bytes, maximum, check) { buffer, count -> text.append(buffer, 0, count) }
    return text.toString()
}

private fun readDiagramBytes(file: File, maximumBytes: Int, check: () -> Unit): ByteArray {
    check()
    val length = file.length()
    if (!file.isFile || length !in 1..maximumBytes.toLong())
        throw IOException("Native diagram output is missing or exceeds its reading limit.")
    val bytes = ByteArray(length.toInt())
    FileInputStream(file).use { input ->
        var offset = 0
        while (offset < bytes.size) {
            check()
            val count = input.read(bytes, offset, minOf(8192, bytes.size - offset))
            if (count < 0) throw IOException("Native diagram output is truncated.")
            offset += count
        }
        if (input.read() != -1) throw IOException("Native diagram output changed after completion.")
    }
    return bytes
}

private inline fun decodeDiagramUtf8(bytes: ByteArray, maximumChars: Int, check: () -> Unit,
    consume: (CharArray, Int) -> Unit): Int {
    val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    var units = 0
    InputStreamReader(ByteArrayInputStream(bytes), decoder).use { input ->
        val buffer = CharArray(4096)
        while (true) {
            check()
            val count = input.read(buffer)
            if (count < 0) break
            if (units > maximumChars - count)
                throw IOException("Native diagram text exceeds its reading limit.")
            units += count
            consume(buffer, count)
        }
    }
    check()
    return units
}
