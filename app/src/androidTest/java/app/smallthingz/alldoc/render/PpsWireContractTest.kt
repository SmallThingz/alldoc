package app.smallthingz.alldoc.render

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PpsWireContractTest {
    private val nonce = "11223344556677889900aabbccddeeff"
    private val pageMeta = """{"nonce":"$nonce","slide":0,"base":1}"""
    private val controlMeta = """{"nonce":"$nonce"}"""

    private fun frame(kind: Int, id: Int, meta: String, raster: Int = 0, report: Int = 0,
        payload: ByteArray = byteArrayOf()): ByteArray {
        val bytes = meta.toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(24 + bytes.size + payload.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("PPS1".toByteArray(Charsets.US_ASCII))
            putInt(kind); putInt(id); putInt(bytes.size); putInt(raster); putInt(report)
            put(bytes); put(payload)
        }.array()
    }

    private fun read(bytes: ByteArray, id: Int, kind: Int, managed: Boolean = false) =
        PpsWire.read(ByteArrayInputStream(bytes), nonce, id, kind, managed)

    @Test fun declineIsStartupOnlyAndErrorCancellationIsNeverADecline() {
        val decline = frame(5, 0, controlMeta)
        assertEquals(PpsWire.DECLINED, read(decline, 0, PpsWire.READY).kind)
        assertThrows(IOException::class.java) { read(frame(5, 1, controlMeta), 1, PpsWire.FULL) }
        assertThrows(IOException::class.java) { read(decline, 1, PpsWire.READY) }
        val error = frame(0, 0, """{"nonce":"$nonce","message":"CANCELLED"}""")
        assertThrows(InterruptedIOException::class.java) { read(error, 0, PpsWire.READY) }
    }

    @Test fun fragmentedFrameReadConsumesExactlyOneAndRejectsBrokenBinding() {
        val page = frame(3, 2, pageMeta, 48, payload = ByteArray(48))
        val closed = frame(4, 3, controlMeta)
        val input = object : ByteArrayInputStream(page + closed) {
            override fun read(bytes: ByteArray, off: Int, len: Int): Int = super.read(bytes, off, minOf(2, len))
        }
        val parsed = PpsWire.read(input, nonce, 2, PpsWire.DETAIL, false)
        assertEquals(1, parsed.integer("base"))
        assertEquals(PpsWire.CLOSED, PpsWire.read(input, nonce, 3, PpsWire.CLOSED, false).kind)
        assertEquals(-1, input.read())
        assertThrows(IOException::class.java) { read(page, 3, PpsWire.DETAIL) }
        assertThrows(IOException::class.java) { read(page, 2, PpsWire.FULL) }
        assertThrows(IOException::class.java) { PpsWire.read(page.inputStream(), "0".repeat(32), 2, PpsWire.DETAIL, false) }
        assertThrows(EOFException::class.java) { read(page.copyOf(page.size - 1), 2, PpsWire.DETAIL) }
        assertThrows(IOException::class.java) {
            read(frame(3, 2, pageMeta.replace("\"slide\":0", "\"slide\":0,\"slide\":0"), 48,
                payload = ByteArray(48)), 2, PpsWire.DETAIL)
        }
    }

    @Test fun reportPresenceAndDeclaredByteLimitsAreCheckedBeforeReadingBodies() {
        val page = frame(2, 1, pageMeta, 48, 1, ByteArray(49))
        assertEquals(1, read(page, 1, PpsWire.FULL, managed = true).report.size)
        assertThrows(IOException::class.java) { read(page, 1, PpsWire.FULL) }
        assertThrows(IOException::class.java) { read(frame(2, 1, pageMeta, 48, payload = ByteArray(48)), 1,
            PpsWire.FULL, managed = true) }
        for ((raster, report) in listOf(Int.MAX_VALUE to 1, 48 to (256 * 1024 + 1), -1 to 1)) {
            val error = assertThrows(IOException::class.java) {
                read(frame(2, 1, pageMeta, raster, report), 1, PpsWire.FULL, managed = true)
            }
            assertFalse("Bounds must fail before any body read", error is EOFException)
        }
    }
}
