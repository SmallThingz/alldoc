package app.smallthingz.alldoc.engine

import android.graphics.fonts.Font
import android.graphics.fonts.FontStyle
import android.graphics.fonts.SystemFonts
import android.os.Build
import android.os.Looper
import android.util.Xml
import androidx.annotation.RequiresApi
import app.smallthingz.alldoc.fonts.DocumentFontLimits
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Collections
import java.util.IdentityHashMap

/** Observed instance attributes, not native-inspected font metadata or a Typeface family match. */
internal class DiagramSystemFontFace internal constructor(
    val file: File?,
    val collectionIndex: Int,
    val weight: Int,
    val italic: Boolean,
    axes: List<DiagramFontAxis>,
    val configuredFamilyOrdinal: Int? = null,
    val configuredFamilyName: String? = null,
    val language: String? = null,
    val variant: String? = null,
    val fallbackFor: String? = null,
) {
    val axes: List<DiagramFontAxis> = Collections.unmodifiableList(axes.toList())
}

/** Null weight means absent in XML; Android 9's parser uses 400 for that absence. */
internal data class DiagramSystemFontAlias(val name: String, val target: String, val weight: Int?)
internal data class CopiedDiagramSystemFont(val file: File, val sha256: String, val bytes: Long,
    val instance: DiagramSystemFontFace)

/**
 * One worker-owned inventory per acquisition/session, never a per-render family resolver.
 * API 29 supplies actual public Font instances but no family/default-Typeface mapping.
 * API 28 reads configured instances only; it cannot prove which ones Typeface successfully loaded.
 */
internal class DiagramSystemFontCatalog private constructor(
    val source: DiagramSystemFontSource,
    entries: List<Pair<DiagramSystemFontFace, Body>>,
    aliases: List<DiagramSystemFontAlias>,
) : Closeable {
    val faces: List<DiagramSystemFontFace> = Collections.unmodifiableList(entries.map { it.first })
    val aliases: List<DiagramSystemFontAlias> = Collections.unmodifiableList(aliases.toList())
    private val bodies = IdentityHashMap<DiagramSystemFontFace, Body>().apply {
        entries.forEach { (face, body) -> put(face, body) }
    }
    private var closed = false

    /** Selection is metadata-only; only acquire() copies and inspects these owned instances. */
    fun ordinaryFaces(check: () -> Unit): List<DiagramSystemFontFace> {
        requireWorker()
        synchronized(this) { kotlin.check(!closed) { "System font inventory is closed" } }
        return selectOrdinaryFaces(faces, check)
    }

    private fun withConfiguration(configuration: DiagramSystemFontCatalog, check: () -> Unit): DiagramSystemFontCatalog {
        val matched = matchConfiguredFaces(faces, configuration.faces, check)
        val entries = synchronized(this) {
            kotlin.check(!closed) { "System font inventory is closed" }
            faces.indices.map { index -> matched[index] to requireNotNull(bodies[faces[index]]) }
        }
        return DiagramSystemFontCatalog(source, entries, configuration.aliases)
    }

    /** Releases the inventory’s font owners. A copy already admitted keeps its own body. */
    @Synchronized override fun close() {
        closed = true
        bodies.clear()
    }

    /**
     * Copies one selected body to a caller-owned fresh path for the existing native inspector.
     * The caller still enforces the aggregate 128 MiB snapshot limit when composing its union.
     * The instance's axes are configured values; they never replace the inspector's axis bounds.
     */
    fun copySelected(face: DiagramSystemFontFace, destination: File, check: () -> Unit): CopiedDiagramSystemFont {
        requireWorker()
        check()
        val body = synchronized(this) {
            kotlin.check(!closed) { "System font inventory is closed" }
            bodies[face] ?: throw IllegalArgumentException("The system font is not owned by this inventory")
        }
        val digest = MessageDigest.getInstance("SHA-256")
        var count = 0L
        var created = false
        try {
            // This staging copy lives only until the font snapshot takes its own verified copy.
            Files.newOutputStream(destination.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { target ->
                created = true
                val bounded = object : OutputStream() {
                    override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
                    override fun write(bytes: ByteArray, offset: Int, length: Int) {
                        check()
                        if (length.toLong() > DocumentFontLimits.FILE_BYTES - count)
                            throw IOException("System font files support up to 32 MiB")
                        target.write(bytes, offset, length)
                        digest.update(bytes, offset, length)
                        count += length
                    }
                }
                body.copyTo(bounded, check)
                if (count == 0L) throw IOException("The selected system font is empty")
                check()
            }
            if (!destination.setReadOnly()) throw IOException("The copied system font could not be made immutable")
            check()
            return CopiedDiagramSystemFont(destination, digest.digest().toHexString(), count, face)
        } catch (failure: Throwable) {
            if (created) try { Files.deleteIfExists(destination.toPath()) }
            catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    private interface Body { fun copyTo(output: OutputStream, check: () -> Unit) }
    private class FileBody(private val root: File, private val file: File) : Body {
        override fun copyTo(output: OutputStream, check: () -> Unit) {
            check()
            if (file.parentFile != root || file.canonicalFile != file)
                throw IOException("The configured system font escaped its font directory")
            Files.newInputStream(file.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { input ->
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    check()
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    output.write(buffer, 0, count)
                }
            }
        }
    }

    companion object {
        // Metadata input bound only; no catalog body is copied during inventory construction.
        private const val CONFIG_BYTES = 1024 * 1024
        private fun requireWorker() {
            check(Looper.myLooper() != Looper.getMainLooper()) { "System font discovery/copy must run on a worker" }
        }
        fun discover(check: () -> Unit): DiagramSystemFontCatalog {
            requireWorker()
            check()
            return if (Build.VERSION.SDK_INT >= 29) PublicFonts.discover(check)
            else {
                kotlin.check(Build.VERSION.SDK_INT == 28) { "System font inventory requires Android 9 or later" }
                fromLegacyConfig(File("/system/etc/fonts.xml").inputStream(), File("/system/fonts"), check)
            }
        }

        /** Missing configuration has no proved family mapping; the caller keeps its bundled substitute. */
        fun discoverOrdinary(check: () -> Unit): DiagramSystemFontCatalog? {
            requireWorker()
            val observed = try { discover(check) }
            catch (_: IOException) { return null }
            catch (_: SecurityException) { return null }
            if (observed.source == DiagramSystemFontSource.ANDROID_FONT_CONFIG) return observed
            val configured = try {
                fromLegacyConfig(File("/system/etc/fonts.xml").inputStream(), File("/system/fonts"), check)
            } catch (_: IOException) { return observed }
            catch (_: SecurityException) { return observed }
            catch (failure: Throwable) {
                try { observed.close() } catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
                throw failure
            }
            return try { observed.withConfiguration(configured, check) }
            finally { configured.close(); observed.close() }
        }

        private data class InstanceKey(val path: String, val index: Int, val weight: Int,
            val italic: Boolean, val axes: List<DiagramFontAxis>)

        private fun instanceKey(face: DiagramSystemFontFace): InstanceKey? = face.file?.let {
            InstanceKey(it.canonicalPath, face.collectionIndex, face.weight, face.italic, face.axes.sortedBy { axis -> axis.tag })
        }

        /** A configuration name is attached only to one exact observed instance, never inferred from its filename. */
        internal fun matchConfiguredFaces(observed: List<DiagramSystemFontFace>, configured: List<DiagramSystemFontFace>,
            check: () -> Unit): List<DiagramSystemFontFace> {
            val byInstance = HashMap<InstanceKey, MutableList<DiagramSystemFontFace>>()
            for (face in configured) {
                check()
                instanceKey(face)?.let { byInstance.getOrPut(it) { ArrayList() }.add(face) }
            }
            return observed.map { face ->
                check()
                val binding = instanceKey(face)?.let { byInstance[it]?.singleOrNull() }
                DiagramSystemFontFace(face.file, face.collectionIndex, face.weight, face.italic, face.axes,
                    binding?.configuredFamilyOrdinal, binding?.configuredFamilyName,
                    binding?.language, binding?.variant, binding?.fallbackFor)
            }
        }

        /** Four real CSS style choices per explicitly configured generic family; no body scan or synthetic italic. */
        internal fun selectOrdinaryFaces(faces: List<DiagramSystemFontFace>, check: () -> Unit): List<DiagramSystemFontFace> {
            val selected = LinkedHashSet<DiagramSystemFontFace>()
            for (family in listOf("sans-serif", "serif", "monospace")) {
                check()
                val group = faces.filter { it.configuredFamilyName == family && it.configuredFamilyOrdinal != null &&
                    it.fallbackFor == null && it.weight in 1..1000 }
                // A repeated configured family has no unique family-owner interpretation here.
                if (group.map { it.configuredFamilyOrdinal }.distinct().size != 1) continue
                for (italic in listOf(false, true)) for (weight in listOf(400, 700)) {
                    check()
                    fun rank(actual: Int): Int = if (weight == 400) when {
                        actual in 400..500 -> actual - 400
                        actual < 400 -> 1000 + 400 - actual
                        else -> 2000 + actual
                    } else if (actual >= 700) actual - 700 else 1000 + 700 - actual
                    group.filter { it.italic == italic }.minWithOrNull(compareBy<DiagramSystemFontFace>(
                        { rank(it.weight) }, { it.file?.path.orEmpty() }, { it.collectionIndex },
                        { it.axes.sortedBy { axis -> axis.tag }.joinToString { axis -> "${axis.tag}=${axis.value}" } }))?.let(selected::add)
                }
            }
            return Collections.unmodifiableList(selected.toList())
        }

        /** Data-only Android 9 format; owns/closes input, reads no body until copySelected. */
        internal fun fromLegacyConfig(input: InputStream, fontDirectory: File, check: () -> Unit): DiagramSystemFontCatalog {
            val bytes = input.use { stream ->
                requireWorker()
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    check()
                    val count = stream.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    if (count > CONFIG_BYTES - output.size()) throw IOException("The system font configuration is too large")
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            val root = fontDirectory.canonicalFile
            val entries = ArrayList<Pair<DiagramSystemFontFace, Body>>()
            val aliases = ArrayList<DiagramSystemFontAlias>()
            val parser = Xml.newPullParser().apply {
                setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
                setInput(ByteArrayInputStream(bytes), null)
            }
            data class Family(val ordinal: Int, val name: String?, val language: String?, val variant: String?)
            data class Instance(val index: Int, val weight: Int, val italic: Boolean, val fallback: String?,
                val axes: MutableList<DiagramFontAxis> = ArrayList(), val filename: StringBuilder = StringBuilder())
            var family: Family? = null
            var instance: Instance? = null
            var familyOrdinal = 0
            var skippedDepth = 0
            var rootSeen = false
            fun attribute(name: String) = parser.getAttributeValue(null, name)
            fun label(value: String?): String? = value?.also {
                if (it.isEmpty() || it.length > 4096) throw IOException("Invalid system font configuration label")
            }
            fun number(name: String, default: Int): Int = attribute(name)?.toIntOrNull()
                ?: if (attribute(name) == null) default else throw IOException("Invalid system font $name")
            try {
                while (true) {
                    check()
                    val event = parser.nextToken()
                    if (event == XmlPullParser.END_DOCUMENT) break
                    if (parser.depth > 32 || event == XmlPullParser.DOCDECL ||
                        event == XmlPullParser.ENTITY_REF && parser.text == null)
                        throw IOException("System font configuration cannot contain a DTD or external entities")
                    if (skippedDepth != 0) {
                        if (event == XmlPullParser.END_TAG && parser.depth == skippedDepth) skippedDepth = 0
                        continue
                    }
                    if (event == XmlPullParser.START_TAG) when {
                        parser.depth == 1 && parser.name == "familyset" && !rootSeen -> rootSeen = true
                        parser.depth == 2 && parser.name == "family" -> {
                            family = Family(familyOrdinal++, label(attribute("name")), label(attribute("lang")), label(attribute("variant")))
                        }
                        parser.depth == 3 && parser.name == "font" && family != null -> {
                            val index = number("index", 0)
                            val weight = number("weight", 400)
                            val style = attribute("style")
                            if (index < 0 || weight !in 0..1000 || style != null && style !in listOf("normal", "italic"))
                                throw IOException("Invalid configured system font instance")
                            instance = Instance(index, weight, style == "italic", label(attribute("fallbackFor")))
                        }
                        parser.depth == 4 && parser.name == "axis" && instance != null -> {
                            val tag = attribute("tag") ?: throw IOException("System font axis has no tag")
                            val value = attribute("stylevalue")?.toFloatOrNull() ?: throw IOException("System font axis has no value")
                            if (tag.length != 4 || tag.any { it.code !in 32..126 } || !value.isFinite() || instance.axes.any { it.tag == tag })
                                throw IOException("Invalid configured system font axis")
                            instance.axes += DiagramFontAxis(tag, value)
                            skippedDepth = parser.depth
                        }
                        parser.depth == 2 && parser.name == "alias" -> {
                            val name = label(attribute("name")) ?: throw IOException("System font alias has no name")
                            val target = label(attribute("to")) ?: throw IOException("System font alias has no target")
                            val weight = attribute("weight")?.let { it.toIntOrNull()?.takeIf { n -> n in 0..1000 }
                                ?: throw IOException("Invalid system font alias weight") }
                            aliases += DiagramSystemFontAlias(name, target, weight)
                            skippedDepth = parser.depth
                        }
                        parser.depth == 1 -> throw IOException("Invalid system font configuration root")
                        else -> skippedDepth = parser.depth
                    }
                    if ((event == XmlPullParser.TEXT || event == XmlPullParser.CDSECT || event == XmlPullParser.ENTITY_REF) &&
                        parser.depth == 3 && instance != null) instance.filename.append(parser.text)
                    if (event == XmlPullParser.END_TAG) when {
                        parser.depth == 3 && parser.name == "font" && instance != null -> {
                            val value = instance
                            val owner = requireNotNull(family)
                            val name = value.filename.toString().trim(' ', '\n', '\r', '\t')
                            if (name.isEmpty() || name.length > 255 || name == "." || name == ".." ||
                                name.any { it == '/' || it == '\\' || it == '\u0000' })
                                throw IOException("Invalid configured system font filename")
                            val file = File(root, name).canonicalFile
                            if (file.parentFile != root) throw IOException("The system font path escaped its font directory")
                            val face = DiagramSystemFontFace(file, value.index, value.weight, value.italic, value.axes,
                                owner.ordinal, owner.name, owner.language, owner.variant, value.fallback)
                            entries += face to FileBody(root, file)
                            instance = null
                        }
                        parser.depth == 2 && parser.name == "family" -> family = null
                    }
                }
            } catch (failure: XmlPullParserException) {
                throw IOException("The Android 9 font configuration is invalid", failure)
            }
            if (!rootSeen || entries.isEmpty()) throw IOException("The system font configuration contains no instances")
            return DiagramSystemFontCatalog(DiagramSystemFontSource.ANDROID_FONT_CONFIG, entries, aliases)
        }
    }

    @RequiresApi(29)
    private object PublicFonts {
        private class MappedBody(private val owner: Font) : Body {
            override fun copyTo(output: OutputStream, check: () -> Unit) {
                // Android creates the public buffer lazily. Only selected faces need one.
                check()
                val source = owner.buffer.asReadOnlyBuffer().apply { position(0) }
                if (source.remaining().toLong() > DocumentFontLimits.FILE_BYTES)
                    throw IOException("System font files support up to 32 MiB")
                val buffer = ByteArray(minOf(32 * 1024, source.remaining().coerceAtLeast(1)))
                while (source.hasRemaining()) {
                    check()
                    val count = minOf(buffer.size, source.remaining())
                    source.get(buffer, 0, count)
                    output.write(buffer, 0, count)
                }
                // Keep the public Font owner alongside its mapped bytes for the entire copy.
                owner.style
            }
        }
        fun discover(check: () -> Unit): DiagramSystemFontCatalog {
            val entries = ArrayList<Pair<DiagramSystemFontFace, Body>>()
            for (font in SystemFonts.getAvailableFonts()) {
                check()
                val style = font.style
                if (font.ttcIndex < 0 || style.weight !in 0..1000 ||
                    style.slant !in listOf(FontStyle.FONT_SLANT_UPRIGHT, FontStyle.FONT_SLANT_ITALIC))
                    throw IOException("Invalid public system font instance")
                val axes = font.axes.orEmpty().map { axis ->
                    if (axis.tag.length != 4 || axis.tag.any { it.code !in 32..126 } || !axis.styleValue.isFinite())
                        throw IOException("Invalid public system font axis")
                    DiagramFontAxis(axis.tag, axis.styleValue)
                }
                if (axes.map { it.tag }.distinct().size != axes.size) throw IOException("Duplicate public system font axes")
                val face = DiagramSystemFontFace(font.file, font.ttcIndex, style.weight,
                    style.slant == FontStyle.FONT_SLANT_ITALIC, axes)
                entries += face to MappedBody(font)
            }
            if (entries.isEmpty()) throw IOException("The public system font inventory is empty")
            return DiagramSystemFontCatalog(DiagramSystemFontSource.ANDROID_SYSTEM_FONTS, entries, emptyList())
        }
    }
}
