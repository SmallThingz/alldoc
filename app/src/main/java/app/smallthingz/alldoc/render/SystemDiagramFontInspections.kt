package app.smallthingz.alldoc.render

import app.smallthingz.alldoc.fonts.InspectedDocumentFont
import java.io.File
import java.io.InterruptedIOException

/** Intrinsic metadata for freshly hashed system font bodies. Each caller owns its decoded lists. */
internal class SystemDiagramFontInspections {
    private data class Key(val executable: File, val sha256: String)

    private val reports = object : LinkedHashMap<Key, ByteArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, ByteArray>): Boolean = size > 12
    }

    fun inspect(module: RenderProcess.Module, sha256: String, check: () -> Unit,
        readReport: () -> ByteArray): InspectedDocumentFont {
        checkCancellation(check)
        // The installed native library is immutable for the life of this app process.
        val key = if (module.packaged) Key(module.executable, sha256) else null
        val cached = key?.let { synchronized(reports) { reports[it] } }?.takeIf { module.available() }
        val wire = cached ?: readReport()
        checkCancellation(check)
        val ownedReport = if (cached == null && key != null && wire.size <= 64 * 1024) wire.copyOf() else null
        val metadata = NativeDocumentFonts.inspection(ownedReport ?: wire)
        checkCancellation(check)
        if (key != null && ownedReport != null) synchronized(reports) { reports[key] = ownedReport }
        return metadata
    }

    private fun checkCancellation(check: () -> Unit) {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Visual preview cancelled")
        check()
    }
}
