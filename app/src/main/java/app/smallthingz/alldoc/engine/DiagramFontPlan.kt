package app.smallthingz.alldoc.engine

import app.smallthingz.alldoc.fonts.DocumentFontLimits
import app.smallthingz.alldoc.fonts.DocumentFontSnapshot
import app.smallthingz.alldoc.fonts.ManagedFontFace
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Collections

internal enum class DiagramFontOrigin { BUNDLED, MANAGED, SYSTEM }
internal data class DiagramFontAxis(val tag: String, val value: Float)
internal enum class DiagramSystemFontSource { ANDROID_SYSTEM_FONTS, ANDROID_FONT_CONFIG }
/** Actual configured instance; omitted axes retain the inspected file defaults, never inferred weight axes. */
internal data class DiagramSystemFontInstance(
    val sha256: String, val collectionIndex: Int, val weight: Int, val italic: Boolean,
    val axes: List<DiagramFontAxis>, val source: DiagramSystemFontSource,
)
internal data class DiagramFontFaceBinding(
    val alias: String,
    val file: File,
    val sha256: String,
    val collectionIndex: Int,
    val family: String,
    val weight: Int,
    val italic: Boolean,
    val axes: List<DiagramFontAxis>,
    val origins: Set<DiagramFontOrigin>,
    val systemInstance: DiagramSystemFontInstance? = null,
)
internal data class DiagramFontPolicy(
    val fallbackFamilies: List<String>,
    val familyAliases: Map<String, List<String>> = emptyMap(),
    val preferBundledSans: Boolean = false,
)

/** Prefer the existing families for covered text. Installed file and catalog faces are the final choices. */
internal fun diagramFallbackFamilies(preferred: List<String>, managed: List<ManagedFontFace>): List<String> {
    val faces = managed.sortedWith(compareBy({ it.sha256 }, { it.metadata.collectionIndex }))
    return (preferred + faces.map { it.metadata.family }).distinctBy { it.trim().lowercase() }
}

/** A captured admitted body set. Native layout chooses faces; raster resolves only its aliases. */
internal class DiagramFontPlan private constructor(
    private val lease: DocumentFontSnapshot,
    private val state: State,
) : Closeable {
    private data class State(
        val faces: List<DiagramFontFaceBinding>,
        val managedGeneration: String,
        val fingerprint: String,
        val wire: ByteArray,
    )
    val generation: String get() = lease.generation
    /** Managed inventory identity remains separate from the admitted union and its layout policy. */
    val managedGeneration: String get() = state.managedGeneration
    val fingerprint: String get() = state.fingerprint
    val snapshotManifest: File get() = lease.manifest
    val faces: List<DiagramFontFaceBinding> get() = state.faces
    private var closed = false

    @Synchronized fun retain(): DiagramFontPlan {
        check(!closed) { "Diagram font plan is closed" }
        val retained = lease.retain()
        return try { DiagramFontPlan(retained, state) }
        catch (failure: Throwable) {
            try { retained.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    /** Caller owns this fresh private path through exact worker retirement, including failures. */
    @Synchronized fun writeTo(file: File) {
        check(!closed) { "Diagram font plan is closed" }
        Files.newOutputStream(file.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use {
            it.write(state.wire)
        }
        if (!file.setReadOnly()) throw IOException("Diagram font plan could not be made immutable")
    }

    @Synchronized override fun close() {
        if (!closed) { closed = true; lease.close() }
    }

    companion object {
        private const val POLICY = "css-real-face-v1"
        private const val BUNDLED_SANS_POLICY = "css-real-face-v2"
        private const val MAX_FACES = 256
        private val SHA = Regex("[0-9a-f]{64}")

        /** snapshot contains the explicit baseline, allowed managed bodies and selected system bodies. */
        fun capture(snapshot: DocumentFontSnapshot, policy: DiagramFontPolicy,
            originsBySha: Map<String, Set<DiagramFontOrigin>>,
            systemInstances: List<DiagramSystemFontInstance> = emptyList()): DiagramFontPlan {
            val lease = snapshot.retain()
            try {
                require(SHA.matches(lease.generation)) { "Invalid diagram font generation" }
                require(systemInstances.size <= MAX_FACES) { "Diagram system instances exceed the native face limit" }
                val configured = systemInstances.map { it.copy(axes = it.axes.toList()) }.sortedBy { it.source.name }
                    .groupBy { it.sha256 to it.collectionIndex }
                val admitted = lease.faces.associateBy { it.sha256 to it.metadata.collectionIndex }
                require(configured.keys.all { it in admitted }) { "System instance body or collection face is not admitted" }
                val aliases = HashSet<String>()
                val identities = HashSet<Pair<String, Int>>()
                var faceBytes = 0
                val faceRows = ArrayList<String>()
                val faces = lease.faces.sortedWith(compareBy({ it.sha256 }, { it.metadata.collectionIndex })).flatMap { source ->
                    val metadata = source.metadata
                    require(SHA.matches(source.sha256) && identities.add(source.sha256 to metadata.collectionIndex)) {
                        "Duplicate or invalid admitted diagram face"
                    }
                    val origins = originsBySha[source.sha256]?.toSortedSet(compareBy { it.name })
                        ?.takeIf { it.isNotEmpty() } ?: throw IllegalArgumentException("Missing diagram font provenance")
                    data class Variant(val weight: Int, val italic: Boolean, val axes: List<DiagramFontAxis>,
                        val proof: DiagramSystemFontInstance?)
                    val variants = LinkedHashMap<Triple<Int, Boolean, List<DiagramFontAxis>>, Variant>()
                    if (origins.any { it != DiagramFontOrigin.SYSTEM }) {
                        val axes = metadata.axes.sortedBy { it.tag }.map { DiagramFontAxis(it.tag, it.defaultValue) }
                        variants[Triple(metadata.weight, metadata.italic, axes)] = Variant(metadata.weight, metadata.italic, axes, null)
                    }
                    for (instance in configured[source.sha256 to metadata.collectionIndex].orEmpty()) {
                        require(DiagramFontOrigin.SYSTEM in origins && instance.weight in 1..1000) { "System instance provenance or style is invalid" }
                        require(instance.axes.map { it.tag }.distinct().size == instance.axes.size) { "Duplicate system font axis" }
                        val ranges = metadata.axes.associateBy { it.tag }
                        val selected = instance.axes.associateBy { it.tag }
                        require(selected.all { (tag, value) ->
                            val range = ranges[tag]
                            range != null && value.value.isFinite() && value.value in range.minimum..range.maximum
                        }) { "System instance axis is not admitted by the inspected font" }
                        val axes = metadata.axes.sortedBy { it.tag }.map {
                            DiagramFontAxis(it.tag, selected[it.tag]?.value ?: it.defaultValue)
                        }
                        val proof = instance.copy(axes = Collections.unmodifiableList(axes))
                        variants[Triple(instance.weight, instance.italic, axes)] = Variant(instance.weight, instance.italic, axes, proof)
                    }
                    variants.values.sortedWith(compareBy({ it.weight }, { it.italic },
                        { it.axes.joinToString { axis -> axis.tag + "=" + axis.value } })).map { variant ->
                        val axes = variant.axes
                        val fields = mutableListOf(
                            "sha256" to quoted(source.sha256), "collectionIndex" to metadata.collectionIndex.toString(),
                            "family" to quoted(label(metadata.family)), "weight" to variant.weight.toString(), "italic" to variant.italic.toString(),
                            "axes" to array(axes.map { obj("tag" to quoted(it.tag), "value" to it.value.toDouble().toString()) }),
                            "origins" to array(origins.map { quoted(it.name) }),
                        )
                        variant.proof?.let { proof -> fields += "systemInstance" to obj(
                            "source" to quoted(proof.source.name), "collectionIndex" to proof.collectionIndex.toString(),
                            "weight" to proof.weight.toString(), "italic" to proof.italic.toString(),
                            "axes" to array(axes.map { obj("tag" to quoted(it.tag), "value" to it.value.toDouble().toString()) })) }
                        val alias = "alldoc-font-" + digest(obj(*fields.toTypedArray()).toByteArray(Charsets.UTF_8))
                        require(aliases.add(alias)) { "Duplicate diagram font alias" }
                        require(aliases.size <= MAX_FACES) { "Diagram font plan exceeds the native face limit" }
                        val row = obj("alias" to quoted(alias), *fields.toTypedArray())
                        faceBytes = Math.addExact(faceBytes, row.toByteArray(Charsets.UTF_8).size)
                        if (faceBytes > DocumentFontLimits.MANIFEST_BYTES) throw IOException("Diagram font plan exceeds supported size")
                        faceRows.add(row)
                        DiagramFontFaceBinding(alias, source.file, source.sha256, metadata.collectionIndex,
                            metadata.family, variant.weight, variant.italic,
                            Collections.unmodifiableList(axes.toList()), Collections.unmodifiableSet(origins.toSet()), variant.proof)
                    }
                }
                require(faces.isNotEmpty()) { "Diagram rendering needs an admitted baseline font" }
                val families = faces.mapTo(HashSet()) { it.family }
                fun targets(values: List<String>): String {
                    require(values.isNotEmpty() && values.size <= faces.size && values.distinct().size == values.size) { "Invalid diagram fallback order" }
                    return array(values.map {
                        require(it in families) { "Diagram fallback is not an admitted family" }
                        quoted(label(it))
                    })
                }
                val aliasRows = ArrayList<String>()
                var policyBytes = 0
                policy.familyAliases.toSortedMap().forEach { (name, targetFamilies) ->
                    val row = obj("name" to quoted(label(name)), "targets" to targets(targetFamilies))
                    policyBytes = Math.addExact(policyBytes, row.toByteArray(Charsets.UTF_8).size)
                    if (policyBytes > DocumentFontLimits.MANIFEST_BYTES) throw IOException("Diagram font policy exceeds supported size")
                    aliasRows.add(row)
                }
                val selectionPolicy = if (policy.preferBundledSans) {
                    val baseline = requireNotNull(faces.firstOrNull {
                        DiagramFontOrigin.BUNDLED in it.origins && it.weight == 400 && !it.italic
                    }) { "Missing bundled diagram font baseline" }
                    if (baseline.family.trim().equals(policy.fallbackFamilies.firstOrNull()?.trim(), ignoreCase = true)) POLICY else BUNDLED_SANS_POLICY
                } else POLICY
                val payload = obj("version" to "1", "generation" to quoted(lease.generation),
                    "selectionPolicy" to quoted(selectionPolicy), "fallbackFamilies" to targets(policy.fallbackFamilies),
                    "familyAliases" to array(aliasRows), "faces" to array(faceRows))
                val bytes = payload.toByteArray(Charsets.UTF_8)
                if (bytes.size > DocumentFontLimits.MANIFEST_BYTES) throw IOException("Diagram font plan exceeds supported size")
                val fingerprint = digest(bytes)
                val wire = obj("version" to "1", "fingerprint" to quoted(fingerprint), "payload" to quoted(payload))
                    .toByteArray(Charsets.UTF_8)
                if (wire.size > DocumentFontLimits.MANIFEST_BYTES) throw IOException("Diagram font plan exceeds supported size")
                val managedBodies = faces.filter { DiagramFontOrigin.MANAGED in it.origins }
                    .map { it.sha256 }.distinct().sorted()
                val managedGeneration = digest(managedBodies.joinToString("") { "$it\n" }.toByteArray(Charsets.US_ASCII))
                return DiagramFontPlan(lease, State(Collections.unmodifiableList(faces.toList()), managedGeneration, fingerprint, wire))
            } catch (failure: Throwable) {
                try { lease.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }

        private fun label(value: String): String {
            require(value.isNotBlank() && value.length <= 4096 && value.none { it.isISOControl() }) { "Invalid diagram font family" }
            return value
        }
        private fun array(values: List<String>): String = values.joinToString(",", "[", "]")
        private fun obj(vararg fields: Pair<String, String>): String = fields.joinToString(",", "{", "}") { quoted(it.first) + ":" + it.second }
        private fun quoted(value: String): String = buildString {
            append('"')
            var i = 0
            while (i < value.length) {
                val c = value[i++]
                if (Character.isHighSurrogate(c)) {
                    require(i < value.length && Character.isLowSurrogate(value[i])) { "Invalid diagram font text" }
                    append(c); append(value[i++]); continue
                }
                require(!Character.isLowSurrogate(c)) { "Invalid diagram font text" }
                when (c) {
                    '"', '\\' -> { append('\\'); append(c) }
                    else -> if (c.code < 32) append("\\u" + c.code.toString(16).padStart(4, '0')) else append(c)
                }
            }
            append('"')
        }
        private fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
    }
}
