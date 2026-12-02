package app.smallthingz.alldoc.engine

import android.content.Context
import android.os.CancellationSignal
import android.os.Looper
import app.smallthingz.alldoc.fonts.DocumentFontSnapshot
import app.smallthingz.alldoc.fonts.DocumentFontStore
import app.smallthingz.alldoc.fonts.DocumentFontLimits
import app.smallthingz.alldoc.fonts.DiagramFontBody
import app.smallthingz.alldoc.fonts.InspectedDocumentFont
import app.smallthingz.alldoc.render.DocRenderCore
import java.io.File
import java.io.IOException
import java.nio.file.Files

/** Session acquisition only: subsequent layouts borrow this immutable plan, without rescanning fonts. */
internal object NativeDiagramFontPlan {
    /** Called once by the document owner; subsequent layouts reuse its captured plan. */
    fun acquireOrdinary(context: Context, store: DocumentFontStore, managed: DocumentFontSnapshot,
        signal: CancellationSignal): DiagramFontPlan {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Diagram font acquisition must run on a worker." }
        signal.throwIfCanceled()
        val catalog = DiagramSystemFontCatalog.discoverOrdinary(signal::throwIfCanceled)
            ?: return acquire(context, store, managed, signal)
        return catalog.use {
            val selected = it.ordinaryFaces(signal::throwIfCanceled)
            acquire(context, store, managed, signal, systemCatalog = it, selectedSystemFaces = selected,
                skipOversizedSystemBodies = true)
        }
    }

    fun acquire(context: Context, store: DocumentFontStore, managed: DocumentFontSnapshot,
        signal: CancellationSignal, familyAliases: Map<String, List<String>> = emptyMap(),
        systemCatalog: DiagramSystemFontCatalog? = null,
        selectedSystemFaces: List<DiagramSystemFontFace> = emptyList(),
        skipOversizedSystemBodies: Boolean = false): DiagramFontPlan {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Diagram font acquisition must run on a worker." }
        signal.throwIfCanceled()
        val selected = selectedSystemFaces.toList()
        val aliases = familyAliases.mapValues { it.value.toList() }.toMap()
        require(selected.size <= 256 && (selected.isEmpty() || systemCatalog != null)) {
            "Diagram system fonts require a bounded explicit selection from an owned inventory"
        }
        val input = managed.retain()
        var staging: File? = null
        var result: DiagramFontPlan? = null
        var primary: Throwable? = null
        try {
            val parent = File(context.cacheDir, "diagram-font-baseline")
            if (!parent.isDirectory && !parent.mkdirs()) throw IOException("Diagram font staging is unavailable")
            val directory = Files.createTempDirectory(parent.toPath(), "request-").toFile()
            staging = directory
            val baseline = NativeDiagramBaseline.export(context, directory, signal)
            val systemBodies = selected.asSequence().mapIndexed { index, face ->
                requireNotNull(systemCatalog).copySelected(face, File(directory, "system-$index.font"), signal::throwIfCanceled)
            }
            val inspector = if (selected.isNotEmpty()) DocRenderCore.diagramSystemFontInspector(context) else null
            result = capturePlan(store, input, baseline, aliases, systemCatalog?.source, systemBodies,
                skipOversizedSystemBodies, check = signal::throwIfCanceled) { file, sha256 ->
                requireNotNull(inspector)(file, sha256, signal::throwIfCanceled)
            }
            signal.throwIfCanceled()
            return requireNotNull(result)
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            var stagingFailure: Throwable? = null
            var inputFailure: Throwable? = null
            var resultFailure: Throwable? = null
            // The transport has joined the exact child before returning or throwing.
            try { staging?.let { if (it.exists() && !it.deleteRecursively()) throw IOException("Cannot retire diagram font staging") } }
            catch (failure: Throwable) { stagingFailure = failure }
            try { input.close() } catch (failure: Throwable) { inputFailure = failure }
            // The result has not escaped when either operation or retirement prevents handoff.
            if (primary != null || stagingFailure != null || inputFailure != null)
                try { result?.close() } catch (failure: Throwable) { resultFailure = failure }
            val failure = primary ?: stagingFailure ?: inputFailure ?: resultFailure
            if (failure != null) {
                // All resources have been attempted before suppression can allocate.
                try {
                    for (cleanup in arrayOf(stagingFailure, inputFailure, resultFailure))
                        if (cleanup != null && cleanup !== failure) failure.addSuppressed(cleanup)
                } catch (_: Throwable) { throw failure }
                if (primary == null) throw failure
            }
        }
    }

    /** Assembles a plan from a borrowed managed lease and one-shot copies in caller-owned staging. */
    internal fun capturePlan(
        store: DocumentFontStore, input: DocumentFontSnapshot, baseline: DiagramFontBaseline,
        aliases: Map<String, List<String>>, systemSource: DiagramSystemFontSource?,
        systemBodies: Sequence<CopiedDiagramSystemFont>, skipOversizedSystemBodies: Boolean,
        snapshotByteLimit: Long = DocumentFontLimits.SNAPSHOT_BYTES, check: () -> Unit,
        inspect: (File, String) -> InspectedDocumentFont,
    ): DiagramFontPlan {
        val origins = input.faces.map { it.sha256 }.distinct().associateWith {
            setOf(DiagramFontOrigin.MANAGED)
        }.toMutableMap()
        origins[baseline.sha256] = origins[baseline.sha256].orEmpty() + DiagramFontOrigin.BUNDLED
        val extras = linkedMapOf(baseline.sha256 to DiagramFontBody(baseline.file, baseline.sha256, baseline.metadata))
        val bodySizes = input.faces.distinctBy { it.sha256 }.associate { it.sha256 to it.file.length() }.toMutableMap()
        bodySizes[baseline.sha256] = baseline.bytes
        var admittedBytes = bodySizes.values.sum()
        if (admittedBytes > snapshotByteLimit) throw IOException("Diagram font snapshot exceeds 128 MiB")
        val instances = ArrayList<DiagramSystemFontInstance>()
        val systemFamilies = ArrayList<String>()
        val configuredAliases = LinkedHashMap<String, MutableList<String>>()
        for (copied in systemBodies) {
            check()
            if (copied.sha256 !in bodySizes) {
                if (copied.bytes > snapshotByteLimit - admittedBytes) {
                    if (!skipOversizedSystemBodies) throw IOException("Diagram font snapshot exceeds 128 MiB")
                    // Keep the required bodies and consider the remaining optional instances.
                    Files.delete(copied.file.toPath())
                    continue
                }
                admittedBytes += copied.bytes
                bodySizes[copied.sha256] = copied.bytes
            }
            val admitted = extras[copied.sha256] ?: DiagramFontBody(copied.file, copied.sha256,
                inspect(copied.file, copied.sha256)).also { extras[copied.sha256] = it }
            // Duplicate configured instances share one admitted body; the copied extra is still caller-owned.
            if (admitted.file != copied.file) Files.delete(copied.file.toPath())
            val face = copied.instance
            val metadata = admitted.metadata.faces.singleOrNull { it.collectionIndex == face.collectionIndex }
                ?: throw IOException("The selected system font collection face is unavailable")
            origins[copied.sha256] = origins[copied.sha256].orEmpty() + DiagramFontOrigin.SYSTEM
            systemFamilies += metadata.family
            // The configured name is an observed mapping, not a family guessed from a file or Typeface.
            face.configuredFamilyName?.let { configuredAliases.getOrPut(it) { ArrayList() }.add(metadata.family) }
            instances += DiagramSystemFontInstance(copied.sha256, face.collectionIndex, face.weight,
                face.italic, face.axes, requireNotNull(systemSource))
        }
        val baselineFamilies = baseline.metadata.faces.map { it.family }
        val fallback = diagramFallbackFamilies(systemFamilies + baselineFamilies, input.faces)
        val capturedAliases = configuredAliases.mapValues { it.value.distinct() } + aliases
        val policy = DiagramFontPolicy(fallback, capturedAliases, preferBundledSans = true)
        return store.acquireDiagramSnapshot(input, extras.values.toList(), check).use { union ->
            // A successful capture already owns its retained handle when use closes the union.
            DiagramFontPlan.capture(union, policy, origins, instances)
        }
    }
}
