package app.smallthingz.alldoc.engine

import android.content.Context
import android.os.CancellationSignal
import android.os.Looper
import app.smallthingz.alldoc.fonts.DocumentFontLimits
import app.smallthingz.alldoc.fonts.InspectedDocumentFont
import app.smallthingz.alldoc.render.DocRenderCore
import app.smallthingz.alldoc.render.NativeDocumentFonts
import app.smallthingz.alldoc.render.RenderProcess
import java.io.File
import java.io.IOException
import org.json.JSONObject

internal data class DiagramFontBaseline(
    val file: File,
    val sha256: String,
    val bytes: Long,
    val metadata: InspectedDocumentFont,
)

/** Exports the existing embedded baseline into caller-owned staging, never into installed fonts. */
internal object NativeDiagramBaseline {
    private val SHA = Regex("[0-9a-f]{64}")

    /** Caller retires this exact staging directory after union-snapshot handoff or any failure. */
    fun export(context: Context, directory: File, signal: CancellationSignal): DiagramFontBaseline {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Diagram font acquisition must run on a worker." }
        signal.throwIfCanceled()
        val module = DocRenderCore.moduleFor(context.applicationContext)
        val wire = RenderProcess.run(module, null, null, 0, 0, 0,
            DocRenderCore.Check { signal.throwIfCanceled(); false }, baselineDirectory = directory)
        signal.throwIfCanceled()
        try {
            val result = JSONObject(String(wire, Charsets.UTF_8))
            if (result.getInt("version") != 1 || result.getString("origin") != "BUNDLED")
                throw IOException("Unexpected diagram baseline provenance")
            val sha = result.getString("sha256")
            val name = result.getString("file")
            val bytes = result.getLong("bytes")
            if (!SHA.matches(sha) || name != "$sha.ttf" || bytes !in 1..DocumentFontLimits.FILE_BYTES)
                throw IOException("Invalid diagram baseline identity")
            val file = File(directory, name)
            if (!file.isFile || file.length() != bytes) throw IOException("Diagram baseline body is unavailable")
            val metadata = NativeDocumentFonts.inspection(result.getJSONObject("metadata").toString().toByteArray(Charsets.UTF_8))
            if (metadata.format.extension != "ttf") throw IOException("Unexpected diagram baseline format")
            // The union owner verifies the exact body digest before admitting its immutable path.
            return DiagramFontBaseline(file, sha, bytes, metadata)
        } catch (failure: org.json.JSONException) {
            throw IOException("The native diagram baseline receipt is incomplete", failure)
        }
    }
}
