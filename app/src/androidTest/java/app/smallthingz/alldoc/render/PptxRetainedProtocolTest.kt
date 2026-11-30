package app.smallthingz.alldoc.render

import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Packaged liballrun + liballrender wire contract, on a dedicated instrumentation turn. */
@RunWith(AndroidJUnit4::class)
class PptxRetainedProtocolTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val paper = "ff091018"
    private val body = "ffeee6db"

    private class Frame(val kind: Int, val id: Int, val meta: JSONObject, val raster: ByteArray)

    private inner class Peer(val child: java.lang.Process, val nonce: String) {
        private val input = DataInputStream(child.inputStream)
        private val reader = Executors.newSingleThreadExecutor()

        fun send(op: String, id: Int, fields: JSONObject = JSONObject()) {
            fields.put("op", op).put("nonce", nonce).put("id", id)
            child.outputStream.write((fields.toString() + "\n").toByteArray(Charsets.UTF_8))
            child.outputStream.flush()
        }

        fun receive(): Frame {
            return reader.submit(Callable {
                val header = ByteArray(24)
                input.readFully(header)
                assertArrayEquals("PPS1".toByteArray(Charsets.US_ASCII), header.copyOf(4))
                val words = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
                val metadataSize = words[3]
                val rasterSize = words[4]
                val reportSize = words[5]
                assertTrue(metadataSize in 1..1024)
                assertTrue(rasterSize in 0..(DocRenderCore.OUTPUT_LIMIT + DocRenderCore.RECEIPT_OVERHEAD +
                    DocRenderCore.WORD_ENVELOPE_BYTES))
                assertEquals("unmanaged child", 0, reportSize)
                val meta = JSONObject(ByteArray(metadataSize).also(input::readFully).toString(Charsets.UTF_8))
                assertEquals(nonce, meta.getString("nonce"))
                val raster = ByteArray(rasterSize).also(input::readFully)
                if (words[1] !in 2..3) assertEquals(0, rasterSize)
                Frame(words[1], words[2], meta, raster)
            }).get(15, TimeUnit.SECONDS)
        }

        fun ready() {
            val ready = receive()
            assertEquals(1, ready.kind)
            assertEquals(0, ready.id)
            assertEquals(0, ready.meta.getInt("slide"))
            assertEquals(5, ready.meta.getInt("pages"))
            assertTrue(ready.meta.getDouble("width_pt") > ready.meta.getDouble("height_pt"))
            assertTrue(ready.meta.has("generation") && ready.meta.isNull("generation"))
        }

        fun stop() {
            try { retireRenderChild(child)?.let { throw it } }
            finally { reader.shutdownNow() }
        }
    }

    private fun withPeer(test: (Peer) -> Unit) {
        val module = DocRenderCore.moduleFor(context)
        val dir = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "pps1-test-").toFile()
        try {
            val slide = File(dir, "input.pptx")
            context.assets.open("examples/office/office-guide.pptx").use { src ->
                slide.outputStream().use { dst -> src.copyTo(dst) }
            }
            val nonce = UUID.randomUUID().toString().replace("-", "")
            assertTrue(RenderProcess.SLOT.tryAcquire(10, TimeUnit.SECONDS))
            try {
                WorkbookProcess.pauseActive()
                val builder = ProcessBuilder(module.launcher.path, Process.myPid().toString(), module.executable.path,
                    "--pptx-session-v1", slide.absolutePath, "0", paper, body, nonce)
                    .directory(dir).redirectError(File(dir, "diagnostics"))
                RenderProcess.bindFontEnvironment(builder, null)
                val peer = Peer(builder.start(), nonce)
                try { test(peer) } finally { peer.stop() }
            } finally { RenderProcess.SLOT.release() }
        } finally { assertTrue(dir.deleteRecursively()) }
    }

    private fun region(base: Int, width: Int, height: Int) = JSONObject().put("base", base)
        .put("left", 0).put("top", 0).put("right", 1).put("bottom", 0.375)
        .put("width", width).put("height", height)

    private fun page(frame: Frame, kind: Int, id: Int, base: Int, inner: String, width: Int, height: Int) {
        assertEquals(kind, frame.kind)
        assertEquals(id, frame.id)
        assertEquals(0, frame.meta.getInt("slide"))
        assertEquals(base, frame.meta.getInt("base"))
        val wire = ByteBuffer.wrap(frame.raster).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("PDR1", frame.raster.copyOfRange(0, 4).toString(Charsets.US_ASCII))
        assertEquals(1, wire.getInt(4))
        assertEquals(paper.toLong(16).toInt(), wire.getInt(8))
        assertEquals(body.toLong(16).toInt(), wire.getInt(12))
        assertEquals(inner, frame.raster.copyOfRange(16, 20).toString(Charsets.US_ASCII))
        assertEquals(1, wire.getInt(20))
        assertEquals(width, wire.getInt(24))
        assertEquals(height, wire.getInt(28))
        assertEquals(0, wire.getInt(32))
        assertEquals(5, wire.getInt(36))
    }

    @Test(timeout = 90_000) fun realWorkerUpgradesFullAndBindsEachDetailToItsLastFull() = withPeer { peer ->
        peer.ready()
        peer.send("full", 1, JSONObject().put("side", 1279))
        page(peer.receive(), 2, 1, 1, "ZFR2", 1279, 720)
        peer.send("detail", 2, region(1, 1279, 270))
        page(peer.receive(), 3, 2, 1, "ZFR3", 1279, 270)
        peer.send("full", 3, JSONObject().put("side", 1407))
        page(peer.receive(), 2, 3, 3, "ZFR4", 1407, 792)
        peer.send("detail", 4, region(3, 1407, 297))
        page(peer.receive(), 3, 4, 3, "ZFR3", 1407, 297)
        peer.send("close", 5)
        val closed = peer.receive()
        assertEquals(4, closed.kind)
        assertEquals(5, closed.id)
        assertTrue(peer.child.waitFor(3, TimeUnit.SECONDS))
        assertEquals(0, peer.child.exitValue())
    }

    @Test(timeout = 90_000) fun oldFullIdIsTerminalEvenForIdenticalSlidePaletteAndSize() = withPeer { peer ->
        peer.ready()
        for (id in 1..2) {
            peer.send("full", id, JSONObject().put("side", 1279))
            page(peer.receive(), 2, id, id, "ZFR2", 1279, 720)
        }
        peer.send("detail", 3, region(1, 1279, 270))
        assertEquals(0, peer.receive().kind)
        assertTrue(peer.child.waitFor(3, TimeUnit.SECONDS))
    }
}
