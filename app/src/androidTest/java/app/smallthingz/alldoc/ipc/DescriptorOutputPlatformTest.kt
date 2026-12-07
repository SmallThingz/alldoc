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

/** Real system descriptors only; do not replace these with JVM Android stubs. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 30)
class DescriptorOutputPlatformTest {
    private inline fun pipe(block: (ParcelFileDescriptor, ParcelFileDescriptor) -> Unit) {
        val pair = ParcelFileDescriptor.createPipe()
        pair[0].use { read -> pair[1].use { write -> block(read, write) } }
    }

    @Test fun flagRoundTripKeepsTheOriginalDescriptorOpen() = pipe { _, writer ->
        val fd = writer.fileDescriptor
        val original = DescriptorFlags.fcntl(writer, OsConstants.F_GETFL)
        try {
            DescriptorFlags.fcntl(writer, OsConstants.F_SETFL, original or OsConstants.O_NONBLOCK)
            assertEquals(original or OsConstants.O_NONBLOCK, Os.fcntlInt(fd, OsConstants.F_GETFL, 0))
            assertTrue(fd.valid())
        } finally { DescriptorFlags.fcntl(writer, OsConstants.F_SETFL, original) }
        assertEquals(original, Os.fcntlInt(fd, OsConstants.F_GETFL, 0))
    }

    @Test fun duplicatingCommandsRemainRefusedWithoutTransferringOwnership() = pipe { _, writer ->
        try {
            DescriptorFlags.fcntl(writer, OsConstants.F_DUPFD)
            fail("This API must not duplicate descriptors")
        } catch (failure: ErrnoException) { assertEquals(OsConstants.EINVAL, failure.errno) }
        assertTrue(writer.fileDescriptor.valid())
        assertTrue(DescriptorFlags.fcntl(writer, OsConstants.F_GETFL) >= 0)
    }

    @Test fun invalidDescriptorPreservesTheSystemError() {
        val pair = ParcelFileDescriptor.createPipe()
        pair[0].use { pair[1].close() }
        try {
            DescriptorFlags.fcntl(pair[1], OsConstants.F_GETFL)
            fail("Closed descriptor must fail")
        } catch (failure: ErrnoException) { assertEquals(OsConstants.EBADF, failure.errno) }
    }

    @Test fun actualOutputWritesAndCloseLeavesTheDescriptorWithItsCaller() = pipe { reader, writer ->
        DescriptorOutput(writer, CancellationSignal(), limit = 16).use { it.write(0x41) }
        assertTrue(writer.fileDescriptor.valid())
        assertEquals(1, Os.write(writer.fileDescriptor, byteArrayOf(0x42), 0, 1))
        val bytes = ByteArray(2)
        assertEquals(2, Os.read(reader.fileDescriptor, bytes, 0, bytes.size))
        assertArrayEquals(byteArrayOf(0x41, 0x42), bytes)
    }
}
