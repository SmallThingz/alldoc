package app.smallthingz.alldoc.core

import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.annotation.RequiresApi
import java.io.FileDescriptor
import java.io.IOException

/** System descriptor operations (NDK fallback on API 28–29); ownership stays with the supplied ParcelFileDescriptor. */
internal object DescriptorFlags {
    @Throws(ErrnoException::class, IOException::class)
    fun fcntl(descriptor: ParcelFileDescriptor, command: Int, argument: Int = 0): Int {
        if (Build.VERSION.SDK_INT >= 30) return Api30.fcntl(descriptor.fileDescriptor, command, argument)
        val result = Legacy.fcntl(descriptor.fd, command, argument)
        if (result < 0) throw ErrnoException("fcntl", -result)
        return result
    }

    // Loaded only on API 28–29. The app library supplies this primitive, not
    // NativeDocuments decoding; never change that library's availability bit.
    private object Legacy {
        private val available = NativeDocumentLibrary.AVAILABLE || try {
            System.loadLibrary("alldoc_app")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        } catch (_: SecurityException) {
            false
        }

        fun fcntl(fd: Int, command: Int, argument: Int): Int {
            if (!available) throw IOException("Native descriptor operations are unavailable.")
            return try { fcntlNative(fd, command, argument) }
            catch (failure: UnsatisfiedLinkError) {
                throw IOException("Native descriptor operations are unavailable.", failure)
            }
        }
    }

    @RequiresApi(30)
    private object Api30 {
        fun fcntl(fd: FileDescriptor, command: Int, argument: Int): Int {
            // Match the legacy bridge: these operations never acquire or release an fd.
            if (command != OsConstants.F_GETFL && command != OsConstants.F_SETFL)
                throw ErrnoException("fcntl", OsConstants.EINVAL)
            while (true) {
                try { return Os.fcntlInt(fd, command, argument) }
                catch (failure: ErrnoException) { if (failure.errno != OsConstants.EINTR) throw failure }
            }
        }
    }

    @JvmStatic private external fun fcntlNative(fd: Int, command: Int, argument: Int): Int
}
