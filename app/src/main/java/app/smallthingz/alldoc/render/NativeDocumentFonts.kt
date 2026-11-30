package app.smallthingz.alldoc.render

import app.smallthingz.alldoc.fonts.*
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import org.json.JSONObject
import kotlin.math.roundToInt

/** Private, versioned response from the same bounded worker that performs layout. */
internal object NativeDocumentFonts {
    const val MAX_FONT_BYTES = 32 * 1024 * 1024
    const val REPORT_LIMIT = 256 * 1024
    private val sha = Regex("[0-9a-f]{64}")
    private fun json(bytes: ByteArray): JSONObject {
        if (bytes.size !in 1..REPORT_LIMIT) throw IOException("Font response exceeds limit")
        val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        return JSONObject(text).also {
            if (it.getInt("version") != 1) throw IOException("Unsupported font response")
            if (it.has("error")) throw IOException(it.getString("error"))
        }
    }
    private fun JSONObject.label(key: String, blank: Boolean = false): String = getString(key).also {
        if (it.length > 4096 || !blank && it.isBlank() || it.any(Char::isISOControl)) throw IOException("Invalid font name")
    }
    fun inspection(bytes: ByteArray): InspectedDocumentFont = checked {
        val root = json(bytes)
        val format = DocumentFontFormat.valueOf(root.getString("format"))
        val values = root.getJSONArray("faces")
        if (values.length() !in 1..16) throw IOException("Invalid font face count")
        val faces = List(values.length()) { i ->
            val face = values.getJSONObject(i)
            val axes = face.getJSONArray("axes")
            if (axes.length() > 64) throw IOException("Invalid variation axis count")
            FontFaceMetadata(face.label("family"), face.label("subfamily", blank = true), face.getInt("weight"),
                face.getBoolean("italic"), face.getInt("collectionIndex"), List(axes.length()) { a ->
                    val axis = axes.getJSONObject(a)
                    FontVariationAxis(axis.getString("tag"), axis.getDouble("minimum").toFloat(),
                        axis.getDouble("default").toFloat(), axis.getDouble("maximum").toFloat())
                })
        }
        if (faces.map { it.collectionIndex } != faces.indices.toList()) throw IOException("Invalid font collection order")
        InspectedDocumentFont(format, faces)
    }
    fun usage(bytes: ByteArray, generation: String, page: Int): DocumentFontUsage = checked {
        val root = json(bytes)
        if (!sha.matches(generation) || root.getString("generation") != generation) throw IOException("Font result generation changed")
        if (root.getString("scope") != "CURRENT_LAYOUT_PRIMARY_FACES") throw IOException("Unsupported font observation scope")
        val values = root.getJSONArray("observations")
        if (values.length() > 128) throw IOException("Font observations exceed limit")
        val observations = List(values.length()) { i ->
            val entry = values.getJSONObject(i)
            val requestedWeight = entry.getInt("requestedWeight")
            val actualWeight = entry.getDouble("resolvedWeight")
            val index = entry.getInt("collectionIndex")
            val digest = entry.getString("sha256")
            if (requestedWeight !in 1..1000 || !actualWeight.isFinite() || actualWeight !in 1.0..1000.0 ||
                index < 0 || !sha.matches(digest)) throw IOException("Invalid observed font identity")
            DocumentFontObservation(entry.label("requestedFamily", blank = true), requestedWeight, entry.getBoolean("requestedItalic"),
                entry.label("resolvedFamily"), entry.label("resolvedStyle", blank = true), actualWeight.roundToInt(),
                entry.getBoolean("resolvedItalic"), digest, index,
                if (entry.isNull("synthesizedBold")) null else entry.getBoolean("synthesizedBold"),
                if (entry.isNull("synthesizedItalic")) null else entry.getBoolean("synthesizedItalic"),
                DocumentFontOriginKind.valueOf(entry.getString("origin")),
                DocumentFontFamilyMatch.valueOf(entry.getString("familyMatch")),
                DocumentFontFaceMatch.valueOf(entry.getString("faceMatch")),
                entry.opt("hasFvar") as? Boolean)
        }
        DocumentFontUsage(generation, page, DocumentFontUsageScope.CURRENT_LAYOUT_PRIMARY_FACES,
            observations.toList(), root.getBoolean("truncated"))
    }
    private inline fun <T> checked(block: () -> T): T = try { block() }
        catch (failure: IOException) { throw failure }
        catch (failure: org.json.JSONException) { throw IOException("Invalid native font response", failure) }
        catch (failure: IllegalArgumentException) { throw IOException("Invalid native font metadata", failure) }
}
