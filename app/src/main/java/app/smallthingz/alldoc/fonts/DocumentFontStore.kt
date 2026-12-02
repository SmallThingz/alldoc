package app.smallthingz.alldoc.fonts

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Metadata comes from the renderer's font parser, never a filename or requested family. */
internal data class FontVariationAxis(val tag: String, val minimum: Float, val defaultValue: Float, val maximum: Float) {
    init {
        require(tag.length == 4 && tag.all { it.code in 32..126 })
        require(minimum.isFinite() && defaultValue.isFinite() && maximum.isFinite())
        require(minimum <= defaultValue && defaultValue <= maximum)
    }
}
internal data class FontFaceMetadata(
    val family: String,
    val subfamily: String,
    val weight: Int,
    val italic: Boolean,
    val collectionIndex: Int,
    val axes: List<FontVariationAxis> = emptyList(),
) {
    init {
        require(family.isNotBlank() && family.length <= 4096)
        require(subfamily.length <= 4096 && weight in 1..1000 && collectionIndex in 0 until DocumentFontLimits.COLLECTION_FACES)
        require(axes.map { it.tag }.distinct().size == axes.size)
    }
}

internal enum class DocumentFontFormat(val extension: String) { TTF("ttf"), OTF("otf"), TTC("ttc") }
/** Matches the bounded native inspector and immutable worker-manifest admission. */
internal object DocumentFontLimits {
    const val FILE_BYTES = 32L * 1024L * 1024L
    const val SNAPSHOT_BYTES = 128L * 1024L * 1024L
    const val COLLECTION_FACES = 16
    const val MANIFEST_BYTES = 128 * 1024
}
internal data class InspectedDocumentFont(val format: DocumentFontFormat, val faces: List<FontFaceMetadata>) {
    init { require(faces.size in 1..DocumentFontLimits.COLLECTION_FACES && faces.map { it.collectionIndex }.distinct().size == faces.size) }
}
internal fun interface DocumentFontInspector {
    /** Runs off Main. Reject unusable font data and honor the caller's cancellation check. */
    fun inspect(file: File, check: () -> Unit): InspectedDocumentFont
}

internal data class DocumentFontOrigin(
    val id: String,
    val label: String,
    val version: String,
    val notice: String,
    val imported: Boolean,
)
internal data class InstalledDocumentFont(
    val sha256: String,
    val bytes: Long,
    val format: DocumentFontFormat,
    val faces: List<FontFaceMetadata>,
    val origins: List<DocumentFontOrigin>,
)
internal data class ManagedFontFace(val file: File, val sha256: String, val metadata: FontFaceMetadata)
/** Intrinsic inspector metadata bound to these bytes; configured instances belong to the plan. */
internal data class DiagramFontBody(val file: File, val sha256: String, val metadata: InspectedDocumentFont)
internal data class DocumentFontInventory(val generation: String, val installed: List<InstalledDocumentFont>)

/** A session keeps this lease through its borrowed render, selection and export operations. */
internal class DocumentFontSnapshot private constructor(
    val generation: String,
    val directory: File,
    val manifest: File,
    faces: List<ManagedFontFace>,
    private val owner: Owner,
) : Closeable {
    internal constructor(generation: String, directory: File, manifest: File, faces: List<ManagedFontFace>, release: () -> Unit) :
        this(generation, directory, manifest, faces, Owner(release))
    val faces: List<ManagedFontFace> = faces.toList()
    private var closed = false
    /** A delayed raster/cache owns a separate handle instead of closing its session's handle. */
    @Synchronized fun retain(): DocumentFontSnapshot {
        check(!closed) { "Font snapshot is closed" }
        owner.retain()
        return try { DocumentFontSnapshot(generation, directory, manifest, faces, owner) }
        catch (failure: Throwable) { owner.release(); throw failure }
    }
    @Synchronized override fun close() {
        if (!closed) { closed = true; owner.release() }
    }
    private class Owner(private val onLastRelease: () -> Unit) {
        private var references = 1
        @Synchronized fun retain() { check(references > 0); references++ }
        @Synchronized fun release() {
            check(references > 0)
            if (--references == 0) onLastRelease()
        }
    }
}

/**
 * App-owned font files only. All methods are blocking and must run on an I/O worker.
 * The manifest is the installed set. Successful older files survive failed imports/downloads.
 */
internal class DocumentFontStore(
    private val root: File,
    private val inspector: DocumentFontInspector,
    private val snapshotCleanup: Executor = SNAPSHOT_CLEANUP,
) {
    private val bodies = File(root, "bodies")
    private val staging = File(root, "staging")
    private val leases = File(root, "leases")
    private val manifest = File(root, "installed.bin")
    private val lockFile = File(root, "registry.lock")

    fun inventory(): DocumentFontInventory = locked {
        val installed = readManifest()
        DocumentFontInventory(generation(installed), installed)
    }

    /**
     * expectedSha256/expectedBytes are required for a catalog download. An imported stream has
     * neither; its identity and face metadata are established from the actual copied bytes.
     */
    fun install(
        input: InputStream,
        origin: DocumentFontOrigin,
        maximumBytes: Long,
        expectedSha256: String? = null,
        expectedBytes: Long? = null,
        check: () -> Unit,
    ): DocumentFontInventory {
        input.use { return installOwnedInput(it, origin, maximumBytes, expectedSha256, expectedBytes, check) }
    }

    private fun installOwnedInput(
        input: InputStream, origin: DocumentFontOrigin, maximumBytes: Long,
        expectedSha256: String?, expectedBytes: Long?, check: () -> Unit,
    ): DocumentFontInventory {
        require(maximumBytes in 1..DocumentFontLimits.FILE_BYTES)
        require((expectedSha256 == null) == (expectedBytes == null))
        require(expectedSha256 == null || SHA.matches(expectedSha256))
        require(expectedBytes == null || expectedBytes in 1..maximumBytes)
        require(origin.imported || expectedSha256 != null)
        require(origin.imported || origin.notice.isNotBlank())
        prepare()
        val temporary = File(staging, UUID.randomUUID().toString())
        try {
            val hash = MessageDigest.getInstance("SHA-256")
            var total = 0L
            FileOutputStream(temporary).use { target ->
                val buffer = ByteArray(32768)
                while (true) {
                    check()
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    if (count.toLong() > maximumBytes - total) throw IOException(
                        if (maximumBytes == DocumentFontLimits.FILE_BYTES) "Font files support up to 32 MiB."
                        else "Downloaded font exceeds its catalog size.")
                    target.write(buffer, 0, count)
                    hash.update(buffer, 0, count)
                    total += count
                }
                target.fd.sync()
            }
            if (total == 0L) throw IOException("Font file is empty")
            val digest = hash.digest().toHexString()
            if (expectedSha256 != null && (expectedSha256 != digest || expectedBytes != total))
                throw IOException("Downloaded font did not match the catalog")
            check()
            val inspected = inspector.inspect(temporary, check)
            check()
            return locked {
                check()
                val before = readManifest()
                val previous = before.singleOrNull { it.sha256 == digest }
                val entry = InstalledDocumentFont(digest, total, inspected.format, inspected.faces.toList(),
                    ((previous?.origins ?: emptyList()) + origin).distinctBy { it.id }.sortedBy { it.id })
                if (previous != null && (previous.bytes != total || previous.format != entry.format || previous.faces != entry.faces))
                    throw IOException("Installed font identity disagrees with its parsed metadata")
                val after = (before.filterNot { it.sha256 == digest } + entry).sortedBy { it.sha256 }
                if (after.sumOf { it.bytes } > DocumentFontLimits.SNAPSHOT_BYTES)
                    throw IOException("Installed document fonts support up to 128 MiB. Remove a font before importing another.")
                snapshotManifestText(after)
                val destination = body(entry)
                var created = false
                if (destination.exists()) verifyBody(destination, entry, check)
                else {
                    Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    created = true
                }
                try {
                    if (!destination.setReadOnly()) throw IOException("Font file could not be made immutable")
                    writeManifest(after)
                } catch (failure: Throwable) {
                    if (created) destination.delete()
                    throw failure
                }
                DocumentFontInventory(generation(after), after)
            }
        } finally {
            temporary.delete()
        }
    }

    fun remove(sha256: String): DocumentFontInventory = locked {
        require(SHA.matches(sha256))
        val before = readManifest()
        val after = before.filterNot { it.sha256 == sha256 }
        if (after.size != before.size) {
            writeManifest(after)
            // Existing session snapshots own hardlinks/copies, so unlinking this name is safe.
            before.filter { it.sha256 == sha256 }.forEach { body(it).delete() }
        }
        DocumentFontInventory(generation(after), after)
    }

    /** The short registry lock ends once immutable paths for this session have been acquired. */
    fun acquire(check: () -> Unit): DocumentFontSnapshot = locked {
        check()
        acquireSnapshot(readManifest(), ::body, emptySet(), check)
    }

    /** PDF cover identity needs the verified generation without linked renderer input files. */
    fun verifiedGeneration(check: () -> Unit): String = locked {
        check()
        val installed = readManifest()
        val fingerprint = generation(installed)
        snapshotManifestText(installed, fingerprint) // Apply the same manifest size bound as a lease.
        installed.forEach { verifyBody(body(it), it, check) }
        check()
        fingerprint
    }

    /** Convenience for the native baseline-only route. */
    fun acquireDiagramSnapshot(
        managed: DocumentFontSnapshot,
        baseline: File,
        baselineSha256: String,
        baselineMetadata: InspectedDocumentFont,
        check: () -> Unit,
    ): DocumentFontSnapshot = acquireDiagramSnapshot(managed,
        listOf(DiagramFontBody(baseline, baselineSha256, baselineMetadata)), check)

    /**
     * Combines a lease with explicitly selected, inspected baseline/system bodies without
     * installing them. The caller binds metadata to SHA in its validated inspection result;
     * copying and checking the bodies here makes this lease independent of those source files.
     */
    fun acquireDiagramSnapshot(
        managed: DocumentFontSnapshot,
        extras: List<DiagramFontBody>,
        check: () -> Unit,
    ): DocumentFontSnapshot {
        require(extras.all { SHA.matches(it.sha256) })
        var acquired: DocumentFontSnapshot? = null
        try { return managed.retain().use { retained -> locked {
            check()
            val sources = HashMap<String, File>()
            val entries = retained.faces.groupBy { it.sha256 }.map { (sha256, faces) ->
                val file = faces.first().file
                val format = DocumentFontFormat.values().singleOrNull { it.extension == file.extension }
                    ?: throw IOException("Font snapshot format is unavailable")
                if (!SHA.matches(sha256) || file.name != "$sha256.${format.extension}" || faces.any { it.file != file })
                    throw IOException("Font snapshot body identity disagrees")
                val bytes = file.length()
                if (!file.isFile || bytes !in 1..DocumentFontLimits.FILE_BYTES)
                    throw IOException("Font snapshot file is unavailable")
                val metadata = InspectedDocumentFont(format, faces.map { it.metadata }.sortedBy { it.collectionIndex })
                sources[sha256] = file
                // Ephemeral entries never enter the installed registry or acquire an origin.
                InstalledDocumentFont(sha256, bytes, format, metadata.faces, emptyList())
            }
            if (generation(entries) != retained.generation) throw IOException("Font snapshot generation disagrees")
            val union = entries.associateBy { it.sha256 }.toMutableMap()
            val copyOnly = HashSet<String>()
            for (extra in extras) {
                check()
                val bytes = extra.file.length()
                if (!extra.file.isFile || bytes !in 1..DocumentFontLimits.FILE_BYTES)
                    throw IOException("Diagram font must be a nonempty file of at most 32 MiB")
                val metadata = InspectedDocumentFont(extra.metadata.format,
                    extra.metadata.faces.sortedBy { it.collectionIndex })
                val entry = InstalledDocumentFont(extra.sha256, bytes, metadata.format, metadata.faces, emptyList())
                val previous = union[extra.sha256]
                if (previous != null && (previous.bytes != bytes || previous.format != metadata.format || previous.faces != metadata.faces))
                    throw IOException("Diagram font identity disagrees with its parsed metadata")
                union[extra.sha256] = entry
                if (copyOnly.add(extra.sha256)) sources[extra.sha256] = extra.file
                else if (sources.getValue(extra.sha256) != extra.file) {
                    // Deduplication cannot silently admit a second file with a false body claim.
                    verifyBody(extra.file, entry, check)
                }
            }
            acquireSnapshot(union.values.sortedBy { it.sha256 }, { sources.getValue(it.sha256) }, copyOnly, check)
                .also { acquired = it }
        } } } catch (failure: Throwable) {
            // The retained input can become its last handle while we copy. If its retirement
            // fails, the completed output still needs an owner to release its independent lease.
            try { acquired?.close() } catch (cleanupFailure: Throwable) {
                if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
            }
            throw failure
        }
    }

    private fun acquireSnapshot(
        installed: List<InstalledDocumentFont>,
        sourceFor: (InstalledDocumentFont) -> File,
        copyOnly: Set<String>,
        check: () -> Unit,
    ): DocumentFontSnapshot {
        if (installed.sumOf { it.bytes } > DocumentFontLimits.SNAPSHOT_BYTES)
            throw IOException("Document font snapshot exceeds 128 MiB")
        val manifestText = snapshotManifestText(installed)
        removeAbandonedSnapshots(check)
        val directory = File(leases, UUID.randomUUID().toString())
        if (!directory.mkdir()) throw IOException("Font snapshot could not be created")
        val channel = FileChannel.open(File(directory, ".lease").toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        val held = try { channel.lock() } catch (failure: Throwable) {
            channel.close(); directory.deleteRecursively(); throw failure
        }
        try {
            val faces = ArrayList<ManagedFontFace>()
            for (entry in installed) {
                check()
                val source = sourceFor(entry)
                val target = File(directory, body(entry).name)
                if (entry.sha256 in copyOnly) copyBody(source, target, entry, check)
                else {
                    verifyBody(source, entry, check)
                    try { Files.createLink(target.toPath(), source.toPath()) }
                    catch (_: UnsupportedOperationException) { copyBody(source, target, entry, check) }
                    catch (failure: IOException) {
                        if (target.exists()) throw failure
                        copyBody(source, target, entry, check)
                    }
                }
                if (!target.setReadOnly()) throw IOException("Font snapshot could not be made immutable")
                entry.faces.forEach { faces += ManagedFontFace(target, entry.sha256, it) }
            }
            val fingerprint = generation(installed)
            val snapshotManifest = File(directory, "manifest.tsv")
            snapshotManifest.writeText(manifestText, Charsets.US_ASCII)
            if (!snapshotManifest.setReadOnly()) throw IOException("Font snapshot manifest could not be made immutable")
            return DocumentFontSnapshot(fingerprint, directory, snapshotManifest, faces) {
                // Graphic/cache handles can retire on Main; their final file work cannot.
                try {
                    snapshotCleanup.execute {
                        try { held.release() } finally { channel.close(); directory.deleteRecursively() }
                    }
                } catch (failure: Throwable) {
                    // A refused task owns nothing. Release only its descriptors here; the next
                    // worker acquisition can retire the abandoned directory without blocking Main.
                    var releaseFailure: Throwable? = null
                    var closeFailure: Throwable? = null
                    try { if (held.isValid) held.release() } catch (caught: Throwable) { releaseFailure = caught }
                    try { channel.close() } catch (caught: Throwable) { closeFailure = caught }
                    releaseFailure?.let(failure::addSuppressed)
                    closeFailure?.let(failure::addSuppressed)
                    throw failure
                }
            }
        } catch (failure: Throwable) {
            try { held.release() } finally { channel.close(); directory.deleteRecursively() }
            throw failure
        }
    }

    private fun removeAbandonedSnapshots(check: () -> Unit) {
        for (directory in leases.listFiles().orEmpty()) {
            if (!directory.isDirectory || !LEASE_NAME.matches(directory.name)) continue
            check()
            val channel = try {
                FileChannel.open(File(directory, ".lease").toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            } catch (failure: NoSuchFileException) {
                // The last owner's cleanup can delete the directory after the sweep finds it.
                if (Files.notExists(directory.toPath())) continue
                throw failure
            }
            channel.use {
                val held = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
                if (held != null) {
                    try { directory.deleteRecursively() } finally { held.release() }
                }
            }
        }
    }

    private fun copyBody(source: File, target: File, entry: InstalledDocumentFont, check: () -> Unit) {
        if (!source.isFile || source.length() != entry.bytes) throw IOException("Font snapshot source is unavailable")
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        FileInputStream(source).use { input -> FileOutputStream(target).use { output ->
            val buffer = ByteArray(32768)
            while (true) {
                check()
                val count = input.read(buffer)
                if (count < 0) break
                if (count == 0) continue
                if (count.toLong() > entry.bytes - total) throw IOException("Font snapshot source exceeded its expected size")
                output.write(buffer, 0, count)
                digest.update(buffer, 0, count)
                total += count
            }
        } }
        if (total != entry.bytes || digest.digest().toHexString() != entry.sha256)
            throw IOException("Font snapshot source did not match its expected identity")
    }

    private fun verifyBody(file: File, entry: InstalledDocumentFont, check: () -> Unit) {
        if (!file.isFile || file.length() != entry.bytes) throw IOException("Installed font file is unavailable")
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        FileInputStream(file).use { input ->
            val buffer = ByteArray(32768)
            while (true) {
                check()
                val count = input.read(buffer)
                if (count < 0) break
                if (count == 0) continue
                if (count.toLong() > entry.bytes - total) throw IOException("Font file exceeded its expected size")
                digest.update(buffer, 0, count)
                total += count
            }
        }
        if (total != entry.bytes || digest.digest().toHexString() != entry.sha256) throw IOException("Installed font file has changed")
    }

    private fun body(entry: InstalledDocumentFont) = File(bodies, "${entry.sha256}.${entry.format.extension}")
    private fun prepare() {
        for (directory in listOf(root, bodies, staging, leases))
            if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Document font storage is unavailable")
    }
    private fun <T> locked(block: () -> T): T {
        prepare()
        return LOCAL_LOCKS.getOrPut(root.canonicalPath) { ReentrantLock() }.withLock {
            FileChannel.open(lockFile.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
                channel.lock().use { block() }
            }
        }
    }
    private fun readManifest(): List<InstalledDocumentFont> {
        if (!manifest.exists()) return emptyList()
        try {
            DataInputStream(FileInputStream(manifest).buffered()).use { input ->
                if (input.readInt() != MAGIC || input.readInt() != VERSION) throw IOException("Unsupported font registry")
                val count = input.readInt()
                if (count < 0 || count > manifest.length() / 32) throw IOException("Invalid font registry")
                val result = ArrayList<InstalledDocumentFont>()
                repeat(count) {
                    val digest = input.readUTF()
                    val bytes = input.readLong()
                    val format = DocumentFontFormat.valueOf(input.readUTF())
                    if (!SHA.matches(digest) || bytes !in 1..DocumentFontLimits.FILE_BYTES) throw IOException("Invalid installed font identity")
                    val faceCount = input.readInt()
                    if (faceCount !in 1..DocumentFontLimits.COLLECTION_FACES || faceCount > manifest.length() / 8) throw IOException("Invalid font faces")
                    val faces = List(faceCount) {
                        val family = input.readUTF(); val subfamily = input.readUTF(); val weight = input.readInt()
                        val italic = input.readBoolean(); val collectionIndex = input.readInt()
                        val axisCount = input.readInt()
                        if (axisCount < 0 || axisCount > manifest.length() / 16) throw IOException("Invalid font axes")
                        val axes = List(axisCount) { FontVariationAxis(input.readUTF(), input.readFloat(), input.readFloat(), input.readFloat()) }
                        FontFaceMetadata(family, subfamily, weight, italic, collectionIndex, axes)
                    }
                    if (faces.map { it.collectionIndex }.distinct().size != faces.size) throw IOException("Duplicate font face")
                    val originCount = input.readInt()
                    if (originCount <= 0 || originCount > manifest.length() / 8) throw IOException("Invalid font origins")
                    val origins = List(originCount) { DocumentFontOrigin(input.readUTF(), input.readUTF(), input.readUTF(), readText(input), input.readBoolean()) }
                    result += InstalledDocumentFont(digest, bytes, format, faces, origins)
                }
                if (input.read() != -1 || result.map { it.sha256 }.distinct().size != result.size) throw IOException("Invalid font registry tail")
                if (result.sumOf { it.bytes } > DocumentFontLimits.SNAPSHOT_BYTES) throw IOException("Installed font registry exceeds the supported snapshot size")
                snapshotManifestText(result)
                return result.sortedBy { it.sha256 }
            }
        } catch (failure: IllegalArgumentException) { throw IOException("Invalid font registry metadata", failure) }
    }
    private fun writeManifest(entries: List<InstalledDocumentFont>) {
        val temporary = File(root, "manifest-${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(temporary).use { file ->
                val output = DataOutputStream(file)
                output.writeInt(MAGIC); output.writeInt(VERSION); output.writeInt(entries.size)
                for (entry in entries) {
                    output.writeUTF(entry.sha256); output.writeLong(entry.bytes); output.writeUTF(entry.format.name)
                    output.writeInt(entry.faces.size)
                    for (face in entry.faces) {
                        output.writeUTF(face.family); output.writeUTF(face.subfamily); output.writeInt(face.weight)
                        output.writeBoolean(face.italic); output.writeInt(face.collectionIndex)
                        output.writeInt(face.axes.size)
                        for (axis in face.axes) {
                            output.writeUTF(axis.tag); output.writeFloat(axis.minimum)
                            output.writeFloat(axis.defaultValue); output.writeFloat(axis.maximum)
                        }
                    }
                    output.writeInt(entry.origins.size)
                    for (origin in entry.origins) {
                        output.writeUTF(origin.id); output.writeUTF(origin.label); output.writeUTF(origin.version)
                        val text = origin.notice.toByteArray(Charsets.UTF_8)
                        output.writeInt(text.size); output.write(text); output.writeBoolean(origin.imported)
                    }
                }
                output.flush(); file.fd.sync()
            }
            Files.move(temporary.toPath(), manifest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { temporary.delete() }
    }
    private fun readText(input: DataInputStream): String {
        val count = input.readInt()
        if (count < 0 || count > manifest.length()) throw IOException("Invalid font notice")
        return ByteArray(count).also { input.readFully(it) }.toString(Charsets.UTF_8)
    }
    private fun generation(entries: List<InstalledDocumentFont>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        // Provenance changes do not alter layout; each body digest identifies all parsed face bytes.
        entries.sortedBy { it.sha256 }.forEach { digest.update((it.sha256 + "\n").toByteArray(Charsets.US_ASCII)) }
        return digest.digest().toHexString()
    }
    private fun snapshotManifestText(entries: List<InstalledDocumentFont>, fingerprint: String = generation(entries)): String = buildString {
        append("ALLDOC-FONTS\t1\n"); append(fingerprint); append('\n')
        for (entry in entries.sortedBy { it.sha256 }) {
            append(entry.sha256); append('\t'); append(entry.bytes); append('\t')
            append(body(entry).name); append('\n')
            // Every character in this protocol is ASCII, so its byte length equals its length.
            if (length > DocumentFontLimits.MANIFEST_BYTES)
                throw IOException("Installed fonts exceed the supported font manifest size. Remove a font before importing another.")
        }
    }
    companion object {
        private const val MAGIC = 0x41444654
        private const val VERSION = 1
        private val SHA = Regex("[0-9a-f]{64}")
        private val LEASE_NAME = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val LOCAL_LOCKS = ConcurrentHashMap<String, ReentrantLock>()
        private val SNAPSHOT_CLEANUP = Executors.newSingleThreadExecutor { task ->
            Thread(task, "alldoc-font-cleanup").apply { isDaemon = true }
        }
    }
}
