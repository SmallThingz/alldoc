package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.graphics.Color
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

private fun argb(color: Int) = String.format(Locale.ROOT, "#%08X", color)

private fun sizeOf(bitmap: Bitmap) = JSONObject()
    .put("width", bitmap.width)
    .put("height", bitmap.height)

private fun sample(x: Int, y: Int, source: Int, control: Int, reader: Int) = JSONObject()
    .put("x", x).put("y", y)
    .put("source", argb(source)).put("control", argb(control)).put("reader", argb(reader))

private class HeadingEndpoint(val sourceColor: Int, val expected: Int, val minimum: Int) {
    var controlPixels = 0L
    var centers = 0L
    var controlMismatches = 0L
    var readerMismatches = 0L
    var firstControlDiff: JSONObject? = null
    var firstReaderDiff: JSONObject? = null

    fun recordCenter(x: Int, y: Int, control: Int, reader: Int) {
        centers++
        if (control != expected) {
            controlMismatches++
            if (firstControlDiff == null) {
                firstControlDiff = sample(x, y, sourceColor, control, reader).put("expected", argb(expected))
            }
        }
        if (reader != expected) {
            readerMismatches++
            if (firstReaderDiff == null) {
                firstReaderDiff = sample(x, y, sourceColor, control, reader).put("expected", argb(expected))
            }
        }
    }

    fun matches() = centers >= minimum && controlMismatches == 0L && readerMismatches == 0L

    fun report() = JSONObject()
        .put("sourceColor", argb(sourceColor)).put("expected", argb(expected))
        .put("controlPixels", controlPixels).put("sourceCenters", centers).put("minimumCenters", minimum)
        .put("controlMismatches", controlMismatches).put("readerMismatches", readerMismatches)
        .put("firstControlDiff", firstControlDiff ?: JSONObject.NULL)
        .put("firstReaderDiff", firstReaderDiff ?: JSONObject.NULL)
}

private fun solidRow(row: IntArray, x: Int, color: Int) =
    row[x - 1] == color && row[x] == color && row[x + 1] == color

internal fun headingPixelDiagnostics(
    source: Bitmap,
    control: Bitmap,
    reader: Bitmap,
    heading: Int,
    body: Int,
    paper: Int,
    phase: String
): JSONObject {
    val width = source.width
    val height = source.height
    val dimensionsMatch = control.width == width && reader.width == width &&
        control.height == height && reader.height == height
    val result = JSONObject().put("phase", phase)
        .put("sourceSize", sizeOf(source)).put("controlSize", sizeOf(control)).put("readerSize", sizeOf(reader))
        .put("dimensionsMatch", dimensionsMatch)
    if (!dimensionsMatch) {
        return result.put("pixelsMatch", false).put("endpointsMatch", false).put("controlHasInkAndPaper", false)
    }

    val headingEndpoint = HeadingEndpoint(Color.rgb(35, 93, 117), heading, 8)
    val bodyEndpoint = HeadingEndpoint(Color.BLACK, body, 8)
    val paperEndpoint = HeadingEndpoint(Color.WHITE, paper, 100)
    var previous = IntArray(width)
    var current = IntArray(width)
    var next = IntArray(width)
    val controlRow = IntArray(width)
    val readerRow = IntArray(width)
    var pixelMismatches = 0L
    var firstPixelDiff: JSONObject? = null
    val probes = JSONArray()
    var oldRoiReader237 = 0
    var oldRoiReader238 = 0

    source.getPixels(current, 0, width, 0, 0, width, 1)
    for (y in 0 until height) {
        if (y < height - 1) source.getPixels(next, 0, width, 0, y + 1, width, 1)
        control.getPixels(controlRow, 0, width, 0, y, width, 1)
        reader.getPixels(readerRow, 0, width, 0, y, width, 1)

        if (phase == "full" && y in 141..143 && width > 100) {
            for (x in 98..100) probes.put(sample(x, y, current[x], controlRow[x], readerRow[x]))
        }
        if (phase == "full" && y in 125 until 165) {
            for (x in 65 until minOf(310, width)) {
                when (readerRow[x]) {
                    0xffededed.toInt() -> oldRoiReader237++
                    0xffeeeeee.toInt() -> oldRoiReader238++
                }
            }
        }
        if (phase == "native" && y in 250..253) {
            // Include one pixel of context around the four native filter neighbors.
            for (x in 174..minOf(177, width - 1)) {
                probes.put(sample(x, y, current[x], controlRow[x], readerRow[x]))
            }
        }

        for (x in 0 until width) {
            val authored = current[x]
            val reference = controlRow[x]
            val actual = readerRow[x]
            if (reference != actual) {
                pixelMismatches++
                if (firstPixelDiff == null) firstPixelDiff = sample(x, y, authored, reference, actual)
            }
            if (reference == heading) headingEndpoint.controlPixels++
            if (reference == body) bodyEndpoint.controlPixels++
            if (reference == paper) paperEndpoint.controlPixels++

            if (x == 0 || y == 0 || x == width - 1 || y == height - 1) continue
            val endpoint = when (authored) {
                headingEndpoint.sourceColor -> headingEndpoint
                bodyEndpoint.sourceColor -> bodyEndpoint
                paperEndpoint.sourceColor -> paperEndpoint
                else -> continue
            }
            if (solidRow(current, x, authored) && solidRow(previous, x, authored) && solidRow(next, x, authored)) {
                endpoint.recordCenter(x, y, reference, actual)
            }
        }
        val reusable = previous
        previous = current
        current = next
        next = reusable
    }

    if (phase == "full") result.put("historicalBodyRoi", JSONObject()
        .put("left", 65).put("top", 125).put("rightExclusive", 310).put("bottomExclusive", 165)
        .put("readerEDEDED", oldRoiReader237).put("readerEEEEEE", oldRoiReader238))
    return result.put("pixelsMatch", pixelMismatches == 0L)
        .put("pixelMismatches", pixelMismatches).put("firstPixelDiff", firstPixelDiff ?: JSONObject.NULL)
        .put("endpointsMatch", headingEndpoint.matches() && bodyEndpoint.matches() && paperEndpoint.matches())
        .put("controlHasInkAndPaper",
            headingEndpoint.controlPixels > 0 && bodyEndpoint.controlPixels > 0 && paperEndpoint.controlPixels > 0)
        .put("heading", headingEndpoint.report()).put("body", bodyEndpoint.report()).put("paper", paperEndpoint.report())
        .put("probes", probes)
}
