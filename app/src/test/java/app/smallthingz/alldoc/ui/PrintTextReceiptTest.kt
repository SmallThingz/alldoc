package app.smallthingz.alldoc.ui

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PrintTextReceiptTest {
    private data class Placement(val tag: Int, val x: Float, val baseline: Float = 50f, val size: Float = 10f)

    // The decoder validates the SFNT signature. These tests exercise only its placement stream.
    private fun commands(version: Int, vararg placements: Placement): List<String> {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeBytes("WPT$version")
            for (value in listOf(0, 100, 100)) out.writeInt(value)
            out.writeFloat(100f); out.writeFloat(100f); out.writeInt(0xffffff)
            out.writeInt(1); out.writeShort(10); out.writeShort(10)
            out.writeByte(1); out.writeByte(8); out.writeBytes("ABCDEF+T")
            for (value in listOf(0, 0, 1000, 1000, 800, -200, 700)) out.writeShort(value)
            out.writeByte(32); out.writeInt(12); out.writeInt(0x00010000); out.writeLong(0)
            out.writeShort(1); out.writeShort(1); out.writeShort(600); out.writeByte(1); out.writeChar('A'.code)
            out.writeShort(placements.size)
            for (glyph in placements) {
                out.writeByte(glyph.tag); out.writeShort(1)
                out.writeFloat(glyph.x); out.writeFloat(glyph.baseline); out.writeFloat(glyph.size)
            }
        }
        val layer = requireNotNull(PrintTextReceipt.read(buffer.toByteArray(), 0, 100, 100, false, { _, _ -> 0xff000000.toInt() }, {}))
        return layer.commands("100", "100", "0", "0", {}).lines().filter { " Tm " in it }
    }

    @Test fun legacyRecordsUseAbsolutePositions() {
        assertEquals(listOf("1 0 0 1 10 50 Tm <0001> Tj", "1 0 0 1 16 50 Tm <0001> Tj"),
            commands(1, Placement(0, 10f), Placement(0, 16f)))
    }

    @Test fun reservedTagsAndFirstContinuationAreRejected() {
        for ((version, tag) in listOf(1 to 128, 2 to 128, 2 to 64, 3 to 0)) {
            assertThrows(IllegalArgumentException::class.java) { commands(version, Placement(tag, 10f)) }
        }
    }

    @Test fun missingContinuityResetsAtAnOtherwiseAdjacentOriginAndGeometryChangesReanchor() {
        val next = 0x80
        val actual = commands(2, Placement(0, 10f), Placement(next, 15f), Placement(0, 21f),
            Placement(next, 28f), Placement(next, 25f), Placement(next, 31f, 49f), Placement(next, 37f, 49f, 9f))
        assertEquals(listOf("1 0 0 1 10 50 Tm [<0001> 100 <0001>] TJ", "1 0 0 1 21 50 Tm [<0001> -100 <0001>] TJ",
            "1 0 0 1 25 50 Tm <0001> Tj", "1 0 0 1 31 51 Tm <0001> Tj", "1 0 0 1 37 51 Tm <0001> Tj"), actual)
    }

    // Deliberately constructed transport control. The measured Roboto run is a separate PDF consumer fixture.
    private fun mixedPacket(commandCount: Int = 5, firstOp: Int = 0, right: Float = 500f, outlineX: Float = 25f, pathRight: Float = 500f, witnessCount: Int = 3): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeBytes("WPT3")
            listOf(0, 100, 100).forEach(out::writeInt)
            out.writeFloat(100f); out.writeFloat(100f); out.writeInt(0xffffff)
            out.writeInt(witnessCount)
            listOf(11, (outlineX.toInt()+1).coerceAtMost(99), 41).take(witnessCount).forEach { out.writeShort(it); out.writeShort(49) }
            out.writeByte(2)
            out.writeByte(0); out.writeByte(8); out.writeBytes("ABCDEF+T")
            listOf(0, 0, 1000, 1000, 800, -200, 700).forEach(out::writeShort)
            out.writeByte(32); out.writeInt(12); out.writeInt(0x00010000); out.writeLong(0)
            out.writeShort(1); out.writeShort(1); out.writeShort(600); out.writeByte(1); out.writeChar('A'.code)
            out.writeByte(1); out.writeShort(1000)
            listOf(800f, -200f, 700f).forEach(out::writeFloat)
            out.writeByte(1); out.writeShort(1836); out.writeFloat(600f); out.writeByte(3); out.writeChars("ffi")
            listOf(0f, 0f, right, 500f).forEach(out::writeFloat); out.writeShort(commandCount)
            fun op(tag: Int, vararg xy: Float) { out.writeByte(tag); xy.forEach(out::writeFloat) }
            op(firstOp,0f,0f); op(1,pathRight,0f); op(1,pathRight,500f); op(1,0f,500f); op(4)
            out.writeShort(3)
            for ((index, resource) in listOf(0, 1, 0).withIndex()) {
                out.writeByte(resource); out.writeShort(1); out.writeFloat(if (resource == 1) outlineX else 10f + index*15f)
                out.writeFloat(50f); out.writeFloat(10f)
            }
        }
        return bytes.toByteArray()
    }

    private fun mixed(bytes: ByteArray, check: () -> Unit = {}) = requireNotNull(
        PrintTextReceipt.read(bytes, 0, 100, 100, false, { _, _ -> 0xff000000.toInt() }, check))

    @Test fun mixedResourceRetainsOriginalPositionAndUnicodeUnderTheOpaqueImage() {
        val layer = mixed(mixedPacket())
        val image = "q 100 0 0 100 9 4 cm /Im0 Do Q\n"
        val page = layer.pageCommands(image,"100","100","9","4",{})
        assertEquals(true, page.startsWith("q\n9 4 100 100 re W n\n"))
        assertEquals(true, page.endsWith("Q\n$image"))
        assertEquals(listOf("1 0 0 1 10 50 Tm <0001> Tj", "1 0 0 1 25 50 Tm <01> Tj", "1 0 0 1 40 50 Tm <0001> Tj"),
            page.lines().filter { " Tm " in it })
        assertEquals(listOf("3 Tr","3 Tr","0 Tr","3 Tr"), page.lines().filter { it.endsWith(" Tr") })
        val data = ByteArrayOutputStream(); val objects = mutableListOf<Int>()
        layer.fonts[1].write(20,data,{ objects += it },{})
        assertEquals(listOf(20,21,22,23),objects)
        val body = data.toString("US-ASCII")
        for (literal in listOf("/Subtype /Type3", "<00> <FF>", "<01> <006600660069>", "600 0 0 0 500 500 d1")) {
            assertEquals(literal,true,body.contains(literal))
        }
        assertEquals(true, layer.serializedBudget() >= data.size().toLong())
    }

    @Test fun malformedOutlineAndMissingWitnessCannotEnterPageCommands() {
        for (bad in listOf(mixedPacket(513),mixedPacket(firstOp=6),mixedPacket(firstOp=1),
            mixedPacket(witnessCount=1),mixedPacket(outlineX=95f,pathRight=Math.nextUp(500f)),mixedPacket(right=499f),mixedPacket(right=50000f),mixedPacket(outlineX=99f),mixedPacket(right=Float.NaN),mixedPacket()+byteArrayOf(0))) {
            assertThrows(IllegalArgumentException::class.java) { mixed(bad) }
        }
        assertEquals(null,PrintTextReceipt.read(mixedPacket(),0,100,100,false,{ _, _ -> -1 },{}))
        var checks = 0
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            mixed(mixedPacket()) { if (++checks == 9) throw java.util.concurrent.CancellationException() }
        }
    }

    @Test fun inwardRoundedIntegerEdgeUsesOutwardMeasuredD1() {
        val resource = mixed(mixedPacket(pathRight=Math.nextUp(500f))).fonts[1]
        val bytes = ByteArrayOutputStream()
        resource.write(10,bytes,{},{})
        assertEquals(true,bytes.toString("US-ASCII").contains("600 0 0 0 501 500 d1"))
    }
}
