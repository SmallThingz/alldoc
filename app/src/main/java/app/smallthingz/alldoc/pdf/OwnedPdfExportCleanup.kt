package app.smallthingz.alldoc.pdf

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ExecutorService
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** One private producer request. No global cache sweep, replacement, or destructor retry. */
internal class OwnedPdfExportCleanup(
    private val attributes: (Path) -> BasicFileAttributes =
        { Files.readAttributes(it, BasicFileAttributes::class.java, NOFOLLOW_LINKS) },
    private val unlink: (Path) -> Boolean = { Files.deleteIfExists(it) },
) : Closeable {
    private var directory: Path? = null
    private var fileKey: Any? = null
    private var started = false
    private var remaining = 0
    private var permit: Semaphore? = null
    private var child: Process? = null
    private var drains: ExecutorService? = null
    private var candidate: Closeable? = null

    val pending: Boolean
        get() = directory != null || permit != null || child != null || drains != null || candidate != null

    fun tryAcquireSlot(slot: Semaphore): Boolean {
        check(permit == null)
        if (!slot.tryAcquire()) return false
        permit = slot
        return true
    }

    fun createDirectory(cache: Path): File {
        check(!started)
        started = true
        val path = Files.createTempDirectory(cache, "pdf-export-")
        directory = path
        remaining = (1 shl OUTPUTS.size) - 1
        fileKey = directoryKey(path)
        return path.toFile()
    }

    fun ownChild(process: Process) { child = process }
    fun ownDrains(workers: ExecutorService) { drains = workers }
    fun ownCandidate(descriptor: Closeable) { candidate = descriptor }

    fun handoffCandidate() {
        check(directory == null && permit == null && child == null && drains == null)
        candidate = null
    }

    fun closeCandidate() {
        candidate?.close()
        candidate = null
    }

    /** First teardown in producer finally; failure leaves exactly these owners for explicit close. */
    fun finishProducer() {
        val failures = PdfCleanupFailures()
        child?.let { process ->
            failures.attempt { stopPdfChild(process) }
            failures.attempt {
                if (process.isAlive) throw IOException("PDF export process has not exited")
                child = null
            }
        }
        // The permit tracks the child lifetime, not file or drain cleanup.
        // No child was started, or its exit has been independently confirmed.
        if (child == null) {
            permit?.release()
            permit = null
        }
        failures.attempt {
            drains?.shutdownNow()
            drains = null
        }
        // Do not unlink while the exact child can still write to this directory.
        if (child == null) failures.attempt { closeDirectory() }
        failures.throwIfFailed()
    }

    private fun closeDirectory() {
        val path = directory ?: return
        // A missing path may have been renamed. A failed initial identity read
        // cannot acquire cleanup authority by observing the path again later.
        val original = fileKey ?: throw IOException("PDF export directory identity is unconfirmed")
        fun verifyDirectory() {
            if (directoryKey(path) != original) throw IOException("PDF export directory identity changed")
        }
        verifyDirectory()
        val failures = PdfCleanupFailures()
        for ((index, name) in OUTPUTS.withIndex()) {
            val bit = 1 shl index
            if ((remaining and bit) != 0) failures.attempt {
                verifyDirectory()
                unlink(path.resolve(name))
                verifyDirectory()
                remaining = remaining and bit.inv()
            }
        }
        failures.throwIfFailed()
        // Nonrecursive: unexpected contents are unconfirmed debt, not authority to sweep.
        verifyDirectory()
        if (!unlink(path)) throw IOException("PDF export directory removal is unconfirmed")
        directory = null
    }

    override fun close() {
        val failures = PdfCleanupFailures()
        failures.attempt { closeCandidate() }
        failures.attempt { finishProducer() }
        failures.throwIfFailed()
    }

    private fun directoryKey(path: Path): Any {
        val current = attributes(path)
        if (!current.isDirectory) throw IOException("PDF export path is not a directory")
        return current.fileKey() ?: throw IOException("PDF export directory has no stable identity")
    }

    private companion object {
        val OUTPUTS = arrayOf("input.pdf", "result.json", "reader-page.pdf")
    }
}

internal class PdfCleanupFailures(private var failure: Throwable? = null) {
    fun attempt(action: () -> Unit) {
        try { action() } catch (error: Throwable) {
            val first = failure
            if (first == null) failure = error else if (error !== first) first.addSuppressed(error)
        }
    }

    fun throwIfFailed() { failure?.let { throw it } }
}

internal fun stopPdfChild(process: Process) {
    process.destroy()
    if (process.isAlive) process.destroyForcibly()
    runCatching { process.inputStream.close() }
    runCatching { process.errorStream.close() }
    runCatching { process.outputStream.close() }
    try { process.waitFor(1, TimeUnit.SECONDS) }
    catch (_: InterruptedException) { Thread.currentThread().interrupt() }
}
