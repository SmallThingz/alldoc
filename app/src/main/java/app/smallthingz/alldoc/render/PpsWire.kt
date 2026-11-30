package app.smallthingz.alldoc.render

import android.util.JsonReader
import android.util.JsonToken
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CodingErrorAction

/** The caller owns the deadline and the exact child pipe. */
internal object PpsWire {
    const val ERROR = 0
    const val READY = 1
    const val FULL = 2
    const val DETAIL = 3
    const val CLOSED = 4
    const val DECLINED = 5
    data class Frame(val kind: Int, val fields: Map<String, Any?>, val raster: ByteArray, val report: ByteArray) {
        fun integer(name: String): Int = (fields[name] as? NumberText)?.text?.toIntOrNull()
            ?: throw IOException("Invalid PPS1 integer")
        fun dimension(name: String): Double {
            val value = (fields[name] as? NumberText)?.text?.toDoubleOrNull() ?: throw IOException("Missing slide size")
            if (!value.isFinite() || value <= 0.0 || value > 20000.0) throw IOException("Invalid slide size")
            return value
        }
    }
    private class NumberText(val text: String)

    fun read(input: InputStream, nonce: String, id: Int, expectedKind: Int, managed: Boolean): Frame {
        val stream = DataInputStream(input)
        val header = ByteBuffer.wrap(ByteArray(24).also(stream::readFully)).order(ByteOrder.LITTLE_ENDIAN)
        if (header.int != 0x31535050) throw IOException("Invalid PPS1 signature")
        val kind = header.int
        if (header.int != id || !(kind == expectedKind || kind == ERROR ||
                expectedKind == READY && id == 0 && kind == DECLINED)) throw IOException("Unexpected PPS1 response")
        val metadata = header.int
        val raster = header.int
        val report = header.int
        val page = kind == FULL || kind == DETAIL
        val maxRaster = DocRenderCore.OUTPUT_LIMIT + DocRenderCore.RECEIPT_OVERHEAD + DocRenderCore.WORD_ENVELOPE_BYTES
        if (metadata !in 2..1024 || (if (page) raster !in 48..maxRaster else raster != 0) ||
            (if (managed && page) report !in 1..NativeDocumentFonts.REPORT_LIMIT else report != 0))
            throw IOException("Invalid PPS1 lengths")
        val bytes = ByteArray(metadata).also(stream::readFully)
        val json = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        val fields = mutableMapOf<String, Any?>()
        JsonReader(StringReader(json)).use { reader ->
            reader.beginObject()
            while (reader.hasNext()) {
                val key = reader.nextName()
                if (fields.containsKey(key)) throw IOException("Duplicate PPS1 field")
                fields[key] = when (reader.peek()) {
                    JsonToken.NULL -> { reader.nextNull(); null }
                    JsonToken.STRING -> reader.nextString()
                    JsonToken.NUMBER -> NumberText(reader.nextString())
                    else -> throw IOException("Invalid PPS1 metadata")
                }
            }
            reader.endObject()
            if (reader.peek() != JsonToken.END_DOCUMENT) throw IOException("Trailing PPS1 metadata")
        }
        val keys = when (kind) {
            READY -> setOf("nonce", "slide", "pages", "width_pt", "height_pt", "generation")
            FULL, DETAIL -> setOf("nonce", "slide", "base")
            ERROR -> setOf("nonce", "message")
            else -> setOf("nonce")
        }
        if (fields.keys != keys || fields["nonce"] != nonce) throw IOException("Unbound PPS1 metadata")
        if (kind == ERROR) {
            val message = fields["message"] as? String ?: throw IOException("Invalid PPS1 diagnostic")
            if (message == "CANCELLED") throw java.io.InterruptedIOException("Visual preview cancelled")
            throw IOException(message.take(256))
        }
        return Frame(kind, fields, ByteArray(raster).also(stream::readFully), ByteArray(report).also(stream::readFully))
    }
}
