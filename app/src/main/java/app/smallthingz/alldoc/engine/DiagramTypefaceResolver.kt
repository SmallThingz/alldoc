package app.smallthingz.alldoc.engine

import android.graphics.Typeface
import android.graphics.fonts.FontVariationAxis
import android.os.Looper
import com.caverock.androidsvg.SVG
import com.caverock.androidsvg.SVGExternalFileResolver
import java.io.Closeable
import java.io.IOException

/** Only aliases selected by native layout are admitted; Android never chooses another family. */
internal class DiagramTypefaceResolver private constructor(
    private val plan: DiagramFontPlan,
    private val typefaces: Map<String, Typeface>,
) : SVGExternalFileResolver(), Closeable {
    val fingerprint: String get() = plan.fingerprint
    private var closed = false

    @Synchronized fun bind(svg: SVG) {
        check(!closed) { "Diagram font resolver is closed" }
        svg.setDocumentFontResolver(this)
    }

    @Synchronized override fun resolveFont(fontFamily: String?, fontWeight: Int, fontStyle: String?): Typeface {
        check(!closed) { "Diagram font resolver is closed" }
        // The alias names the effective face, including axes/style. Reapplying a requested
        // bold/italic value here could synthesize a different face after native measurement.
        return typefaces[fontFamily] ?: throw IllegalArgumentException("The diagram references an unbound font alias")
    }

    @Synchronized override fun close() {
        if (!closed) { closed = true; plan.close() }
    }

    companion object {
        /** usedAliases comes from this successful worker result, not a mutable current registry. */
        fun create(plan: DiagramFontPlan, usedAliases: Set<String>, check: () -> Unit): DiagramTypefaceResolver {
            kotlin.check(Looper.myLooper() != Looper.getMainLooper()) { "Diagram font loading must run on a worker." }
            check()
            val retained = plan.retain()
            try {
                val faces = retained.faces.associateBy { it.alias }
                require(usedAliases.all { it in faces }) { "Native diagram font identity does not match its plan" }
                val loaded = LinkedHashMap<String, Typeface>()
                for (alias in usedAliases.sorted()) {
                    check()
                    val face = faces.getValue(alias)
                    val typeface = Typeface.Builder(face.file)
                        .setTtcIndex(face.collectionIndex)
                        .setFontVariationSettings(face.axes.map { FontVariationAxis(it.tag, it.value) }.toTypedArray())
                        .setWeight(face.weight)
                        .setItalic(face.italic)
                        .build() ?: throw IOException("The selected diagram font could not be loaded")
                    check()
                    loaded[alias] = typeface
                }
                return DiagramTypefaceResolver(retained, loaded.toMap())
            } catch (failure: Throwable) {
                try { retained.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }
    }
}
