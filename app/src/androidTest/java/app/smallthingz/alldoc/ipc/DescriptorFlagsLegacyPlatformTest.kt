package app.smallthingz.alldoc.ipc

import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import app.smallthingz.alldoc.core.DescriptorFlags
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Original instrumentation runner, real pipes and packaged JNI; never JVM Android stubs.
 * Keep the API 30+ system-fcntl tests separate: that public method is unavailable here. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 28, maxSdkVersion = 29)
class DescriptorFlagsLegacyPlatformTest {
    private inline fun pipe(block: (ParcelFileDescriptor, ParcelFileDescriptor) -> Unit) {
        val pair = ParcelFileDescriptor.createPipe()
        pair[0].use { read -> pair[1].use { write -> block(read, write) } }
    }

    @Test fun nativeFlagsRoundTripPreservesTheCallerDescriptor() = pipe { reader, writer ->
        val original = DescriptorFlags.fcntl(writer, OsConstants.F_GETFL)
        try {
            DescriptorFlags.fcntl(writer, OsConstants.F_SETFL, original or OsConstants.O_NONBLOCK)
            assertEquals(original or OsConstants.O_NONBLOCK, DescriptorFlags.fcntl(writer, OsConstants.F_GETFL))
            assertTrue(writer.fileDescriptor.valid())
            assertEquals(1, Os.write(writer.fileDescriptor, byteArrayOf(0x41), 0, 1))
            val bytes = ByteArray(1)
            assertEquals(1, Os.read(reader.fileDescriptor, bytes, 0, 1))
            assertArrayEquals(byteArrayOf(0x41), bytes)
        } finally { DescriptorFlags.fcntl(writer, OsConstants.F_SETFL, original) }
        assertEquals(original, DescriptorFlags.fcntl(writer, OsConstants.F_GETFL))
    }

    @Test fun nativeDuplicateCommandFailsWithoutTakingOwnership() = pipe { _, writer ->
        try {
            DescriptorFlags.fcntl(writer, OsConstants.F_DUPFD)
            fail("Flags must not duplicate descriptors")
        } catch (failure: ErrnoException) { assertEquals(OsConstants.EINVAL, failure.errno) }
        assertTrue(writer.fileDescriptor.valid())
        assertTrue(DescriptorFlags.fcntl(writer, OsConstants.F_GETFL) >= 0)
    }

    @Test fun actualOutputUsesNativeFlagsAndLeavesCloseToItsCaller() = pipe { reader, writer ->
        DescriptorOutput(writer, CancellationSignal(), limit = 16).use { it.write(0x41) }
        assertTrue(writer.fileDescriptor.valid())
        assertEquals(1, Os.write(writer.fileDescriptor, byteArrayOf(0x42), 0, 1))
        val bytes = ByteArray(2)
        assertEquals(2, Os.read(reader.fileDescriptor, bytes, 0, bytes.size))
        assertArrayEquals(byteArrayOf(0x41, 0x42), bytes)
    }
}
