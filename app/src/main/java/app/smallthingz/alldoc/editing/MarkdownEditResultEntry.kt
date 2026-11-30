package app.smallthingz.alldoc.editing

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.Looper
import android.os.Process
import app.smallthingz.alldoc.api.MarkdownEditAndroid
import java.io.IOException
import java.io.InputStream

/** Worker-only entry admission. The transfer owner separately commits input and request binding. */
internal object MarkdownEditResultEntry {
    fun capture(activity: Activity): MarkdownEditTransferRecords.Binding {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Edit admission requires a worker." }
        val component = requireNotNull(activity.callingActivity) {
            "Markdown editing requires a calling activity and an activity result."
        }
        require(activity.callingPackage == component.packageName) { "The calling app changed." }
        val application = activity.packageManager.getActivityInfo(component, 0).applicationInfo
        if (Build.VERSION.SDK_INT >= 35) {
            val initial = activity.getInitialCaller()
            requireInitialCallerMatches(initial.getUid(), initial.getPackage(), application.uid, component.packageName)
        }
        val forbidden = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NEW_DOCUMENT or
            Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK or
            Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
            Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_FORWARD_RESULT
        require(activity.intent.flags and forbidden == 0) {
            "This editor requires a standard activity-result launch."
        }
        val request = MarkdownEditAndroid.readRequest(activity, activity.intent)
        val uri = Uri.parse(request.inputUri)
        val providerUid = activity.packageManager.resolveContentProvider(uri.authority.orEmpty(), 0)
            ?.applicationInfo?.uid
        require(providerUid == application.uid || activity.checkUriPermission(uri, -1, application.uid,
            Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED) {
            "The calling app cannot read this input."
        }
        return MarkdownEditTransferRecords.bind(
            MarkdownEditTransferRecords.Caller(application.uid, component.packageName),
            component.flattenToString(), request)
    }

    /** API 35 may withhold both identity fields even for a valid activity-result caller. */
    internal fun requireInitialCallerMatches(initialUid: Int, initialPackage: String?,
        expectedUid: Int, expectedPackage: String) {
        val unavailable = initialUid == Process.INVALID_UID && initialPackage == null
        require(unavailable || initialUid == expectedUid && initialPackage == expectedPackage) {
            "The initial caller does not match the result recipient."
        }
    }

    /** The admission owner cancels off Main and joins the reader before releasing its lease. */
    internal fun withInputCancellation(raw: InputStream, signal: CancellationSignal): InputStream {
        val wrapped = object : InputStream() {
            private val closeLock = Any()
            @Volatile private var closeAttempted = false
            private var closeFailure: IOException? = null

            private fun closeRaw() = synchronized(closeLock) {
                if (!closeAttempted) {
                    closeAttempted = true
                    try { raw.close() } catch (failure: IOException) { closeFailure = failure }
                }
                closeFailure?.let { throw it }
                Unit
            }

            fun cancelRead() {
                // Never clear this listener from inside itself: CancellationSignal waits for it.
                try { closeRaw() } catch (_: IOException) { /* Normal close reports this failure. */ }
            }

            private fun readChecked(read: () -> Int): Int {
                signal.throwIfCanceled()
                if (closeAttempted) throw IOException("The Markdown input is closed.")
                val result = try { read() } catch (failure: IOException) {
                    signal.throwIfCanceled()
                    throw failure
                }
                signal.throwIfCanceled()
                return result
            }

            override fun read(): Int = readChecked { raw.read() }
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                readChecked { raw.read(bytes, offset, length) }

            override fun close() {
                signal.setOnCancelListener(null)
                closeRaw()
            }
        }
        return try {
            signal.setOnCancelListener { wrapped.cancelRead() }
            signal.throwIfCanceled()
            wrapped
        } catch (failure: Throwable) {
            try { wrapped.close() } catch (closing: Throwable) { failure.addSuppressed(closing) }
            throw failure
        }
    }

    /** Pass as the transfer owner's worker-only supplier; never invoked during entry parsing. */
    fun openInput(context: Context, binding: MarkdownEditTransferRecords.Binding,
        signal: CancellationSignal): InputStream {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Edit input requires a worker." }
        signal.throwIfCanceled()
        val descriptor = context.contentResolver.openAssetFileDescriptor(
            Uri.parse(binding.request.inputUri), "r", signal)
            ?: throw IOException("The Markdown input is unavailable.")
        return try {
            signal.throwIfCanceled()
            withInputCancellation(descriptor.createInputStream(), signal)
        } catch (failure: Throwable) {
            try { descriptor.close() } catch (closing: Throwable) { failure.addSuppressed(closing) }
            throw failure
        }
    }
}
