package app.smallthingz.alldoc.engine

import org.json.JSONObject
import java.io.IOException
import java.util.Collections

/** Immutable, bounded same-layout observations; this is not a whole-document font inventory. */
internal class DiagramFontUsage(
    val generation: String,
    val planFingerprint: String,
    usedAliases: Set<String>,
    val wire: String,
    val rasterFontsUnused: Boolean = false,
) {
    val usedAliases: Set<String> = Collections.unmodifiableSet(usedAliases.toSortedSet())
    init {
        require(SHA.matches(generation) && SHA.matches(planFingerprint))
        require(this.usedAliases.size <= 256 && this.usedAliases.all(ALIAS::matches))
        require(wire.length <= MAX_WIRE_BYTES && wire.toByteArray(Charsets.UTF_8).size <= MAX_WIRE_BYTES)
    }
    val retainedUtf16Bytes: Long get() = wire.length.toLong() * 2L

    fun requirePlan(plan: DiagramFontPlan) {
        if (generation != plan.generation || planFingerprint != plan.fingerprint ||
            !plan.faces.mapTo(HashSet()) { it.alias }.containsAll(usedAliases))
            throw IOException("The diagram font result does not match its captured plan")
    }

    companion object {
        const val MAX_WIRE_BYTES = 128 * 1024
        private val SHA = Regex("[0-9a-f]{64}")
        private val ALIAS = Regex("alldoc-font-[0-9a-f]{64}")

        fun read(value: JSONObject, rasterFontsUnused: Boolean = false): DiagramFontUsage {
            fun invalid(): Nothing = throw IOException("The diagram font report is incomplete")
            val generation = value.opt("generation") as? String ?: invalid()
            val fingerprint = value.opt("planFingerprint") as? String ?: invalid()
            val aliases = value.optJSONArray("usedAliases") ?: invalid()
            val observations = value.optJSONArray("observations") ?: invalid()
            if (value.opt("version") != 1 || value.opt("scope") != "OBSERVED_DIAGRAM_SPANS" ||
                value.opt("truncated") !is Boolean || !SHA.matches(generation) || !SHA.matches(fingerprint) ||
                aliases.length() > 256 || observations.length() > 128) invalid()
            val used = LinkedHashSet<String>()
            for (index in 0 until aliases.length()) {
                val alias = aliases.opt(index) as? String ?: invalid()
                if (!ALIAS.matches(alias) || !used.add(alias)) invalid()
            }
            for (index in 0 until observations.length()) {
                val row = observations.optJSONObject(index) ?: invalid()
                if (row.opt("alias") !in used) invalid()
            }
            val wire = value.toString()
            if (wire.length > MAX_WIRE_BYTES || wire.toByteArray(Charsets.UTF_8).size > MAX_WIRE_BYTES) invalid()
            return DiagramFontUsage(generation, fingerprint, used, wire, rasterFontsUnused)
        }
    }
}
