package app.smallthingz.alldoc.editing

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import app.smallthingz.alldoc.api.MarkdownEditAndroid
import app.smallthingz.alldoc.api.MarkdownEditWire
import java.io.File
import java.io.FileNotFoundException
import java.io.InterruptedIOException
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

/** Only committed, request-bound edited.md payloads enter this provider branch. */
internal object MarkdownEditResultFiles {
    data class Caller(val uid: Int, val pid: Int, val packageName: String)

    // Dispatch only. Canonical URI, caller, permission and durable record checks run on the worker.
    fun handles(uri: Uri): Boolean = uri.pathSegments.firstOrNull() == "edit-results"

    fun open(context: Context, uri: Uri, mode: String, caller: Caller,
        cancellation: CancellationSignal? = null): ParcelFileDescriptor = worker(cancellation) {
        if (mode != "r") throw FileNotFoundException("Markdown results are read-only.")
        val id = requestId(uri)
        val boundCaller = requireCaller(context, caller, uri)
        io(context).withPublished(id, boundCaller) { file, result ->
            requireResult(uri, result)
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }
    }

    fun type(context: Context, uri: Uri, caller: Caller): String = worker {
        val id = requestId(uri)
        val boundCaller = requireCaller(context, caller, uri)
        io(context).withPublished(id, boundCaller) { _, result ->
            requireResult(uri, result)
            "text/markdown"
        }
    }

    fun query(context: Context, uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?, caller: Caller): Cursor = worker {
        require(selection == null && selectionArgs == null && sortOrder == null) {
            "Markdown result queries do not support selection or sorting."
        }
        val columns = projection?.toList() ?: listOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        require(columns.all { it == OpenableColumns.DISPLAY_NAME || it == OpenableColumns.SIZE }) {
            "Unsupported Markdown result column."
        }
        val id = requestId(uri)
        val boundCaller = requireCaller(context, caller, uri)
        io(context).withPublished(id, boundCaller) { _, result ->
            val edited = requireResult(uri, result)
            MatrixCursor(columns.toTypedArray(), 1).apply {
                addRow(columns.map { if (it == OpenableColumns.DISPLAY_NAME) MarkdownEditWire.RESULT_LEAF else edited.resultBytes })
            }
        }
    }

    /** call() has no framework URI read check: validate the exact argument and actual Binder caller. */
    fun acknowledge(context: Context, argument: String?, extras: Bundle?, caller: Caller): Bundle = worker {
        val uri = Uri.parse(requireNotNull(argument) { "Missing Markdown result URI." })
        val id = requestId(uri)
        val boundCaller = requireCaller(context, caller, uri)
        val committed = io(context).acknowledge(id, boundCaller) { edited ->
            requireResult(uri, edited)
            MarkdownEditAndroid.readAcknowledgment(extras, edited)
        }
        check(committed.record.state == MarkdownEditTransferRecords.State.ACKNOWLEDGED)
        // This bridge performs no payload deletion or grant revocation.
        MarkdownEditAndroid.acknowledgmentReplyBundle(MarkdownEditWire.Cleanup.PENDING)
    }

    internal fun requestId(uri: Uri): String {
        val segments = uri.pathSegments
        require(segments.size == 3 && segments[0] == "edit-results" && segments[2] == MarkdownEditWire.RESULT_LEAF) {
            "Unsupported Markdown result path."
        }
        val id = UUID.fromString(segments[1]).toString()
        require(uri.toString() == "content://${MarkdownEditWire.RESULT_AUTHORITY}/edit-results/$id/${MarkdownEditWire.RESULT_LEAF}") {
            "Noncanonical Markdown result URI."
        }
        return id
    }

    private fun requireCaller(context: Context, caller: Caller, uri: Uri): MarkdownEditTransferRecords.Caller {
        require(caller.uid >= 0 && caller.pid > 0 && caller.packageName.isNotEmpty()) { "Missing result caller." }
        if (context.packageManager.getApplicationInfo(caller.packageName, 0).uid != caller.uid ||
            context.checkUriPermission(uri, caller.pid, caller.uid, Intent.FLAG_GRANT_READ_URI_PERMISSION) !=
                PackageManager.PERMISSION_GRANTED) throw SecurityException("The caller cannot read this Markdown result.")
        return MarkdownEditTransferRecords.Caller(caller.uid, caller.packageName)
    }

    private fun requireResult(uri: Uri, result: MarkdownEditWire.Result): MarkdownEditWire.Edited {
        val edited = result as? MarkdownEditWire.Edited ?: throw FileNotFoundException("No published Markdown result.")
        require(edited.resultUri == uri.toString()) { "The retained Markdown result URI changed." }
        return edited
    }

    private fun io(context: Context) = MarkdownEditTransferIo(File(context.filesDir, "markdown-edit-results"))

    /** Wait for the actual worker on interruption, then close any undelivered descriptor/cursor. */
    private fun <T> worker(cancellation: CancellationSignal? = null, action: () -> T): T {
        val task = Worker.submit<T> {
            cancellation?.throwIfCanceled()
            val value = action()
            try { cancellation?.throwIfCanceled(); value }
            catch (failure: Exception) {
                if (value is AutoCloseable) try { value.close() } catch (closing: Exception) { failure.addSuppressed(closing) }
                throw failure
            }
        }
        var interrupted = false
        try {
            while (true) {
                try {
                    val value = task.get()
                    if (!interrupted) return value
                    val failure = InterruptedIOException("Markdown result delivery was interrupted.")
                    if (value is AutoCloseable) try { value.close() } catch (closing: Exception) { failure.addSuppressed(closing) }
                    throw failure
                } catch (_: InterruptedException) {
                    interrupted = true
                } catch (failure: ExecutionException) {
                    throw failure.cause ?: failure
                }
            }
        } finally { if (interrupted) Thread.currentThread().interrupt() }
    }

    private val Worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "alldoc-edit-result-provider").apply { isDaemon = true }
    }
}
