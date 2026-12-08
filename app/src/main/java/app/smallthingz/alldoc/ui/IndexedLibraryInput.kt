package app.smallthingz.alldoc.ui

import android.app.Application
import android.net.Uri
import android.os.CancellationSignal
import android.os.Looper
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.util.Log
import app.smallthingz.alldoc.sources.DocumentSnapshot
import app.smallthingz.alldoc.state.LibraryCatalog
import app.smallthingz.alldoc.state.LibraryDocument
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** One row selected in the receiving window. No Activity or catalog cursor leaves the UI. */
internal class IndexedLibraryInput(private val app: Application, private val row: LibraryDocument) {
    private val signal = CancellationSignal()
    private val started = AtomicBoolean()
    @Volatile private var changed = false

    fun uri() = row.uri
    fun displayName() = row.displayTitle

    /** The original reader worker takes the read-only descriptor exactly once. */
    fun openReadFd(): Int {
        check(Looper.myLooper() !== Looper.getMainLooper())
        if (!started.compareAndSet(false, true)) return -1
        return try {
            signal.throwIfCanceled()
            val current = LibraryCatalog(app).use { it.location(row.uri) }
            if (current == null || current.id != row.id || current.revision != row.revision) return -4
            val (file, digest) = DocumentSnapshot.admit(app, Uri.parse(row.uri), row.title, row.mimeType, signal)
            try {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                    if (!file.delete()) throw IOException("Could not release document snapshot.")
                    signal.throwIfCanceled()
                    changed = row.hash != null && digest != row.hash
                    fd.detachFd()
                }
            } finally { if (file.exists()) file.delete() }
        } catch (_: OperationCanceledException) { -2 }
        catch (_: SecurityException) { -3 }
        catch (_: FileNotFoundException) { -4 }
        catch (_: Exception) { -1 }
    }

    /** Main-thread publication after this exact ticket successfully opened in the reader. */
    fun accepted() {
        if (!changed || signal.isCanceled) return
        changed = false
        ReaderStateQueue.afterWrites {
            try { LibraryCatalog(app).use { it.invalidate(row) } }
            catch (failure: Exception) { Log.w("AllDoc", "Could not update the changed library entry.", failure) }
        }
    }

    fun close() = signal.cancel()
}
