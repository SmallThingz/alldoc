package app.smallthingz.alldoc.core

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import java.io.IOException

/** Public NDK descriptor operations; ownership stays with the supplied ParcelFileDescriptor. */
internal object DescriptorFlags {
    @Throws(ErrnoException::class, IOException::class)
    fun fcntl(descriptor: ParcelFileDescriptor, command: Int, argument: Int = 0): Int {
        if (!NativeDocuments.isAvailable()) throw IOException("Native descriptor operations are unavailable.")
        val result = fcntlNative(descriptor.fd, command, argument)
        if (result < 0) throw ErrnoException("fcntl", -result)
        return result
    }

    @JvmStatic private external fun fcntlNative(fd: Int, command: Int, argument: Int): Int
}
