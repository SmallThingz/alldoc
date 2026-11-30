package app.smallthingz.alldoc.core

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class OdpFrameWireTest {
    @Test fun nativePackagedAndFlatGuidesResolveTheSameFiveSlides() {
        assumeTrue("Native host tests require explicit opt-in", java.lang.Boolean.getBoolean("alldoc.nativeHostTests"))
        assumeTrue(NativeDocuments.isAvailable())
        fun guide(ext: String): Document {
            val file = File("src/main/assets/examples/office/office-guide.$ext")
            return NativeDocuments.preview(file.readBytes(), file.name, null)
        }
        val doc = guide("odp")
        assertEquals(doc, guide("fodp"))
        assertEquals(5, doc.sections.size)
        val slide = doc.sections[1]
        assertEquals(listOf("Read without interruption", "Normal view scrolls from top to bottom.", "AllDoc / 2 of 5"),
            slide.blocks.map { it.text })
        val placed = requireNotNull(slide.placement)
        assertEquals(793701, placed.width)
        assertEquals(446457, placed.height)
        assertEquals(listOf(OdpTextFrame(42520, 56693, 680315, 85039, 0, 1),
            OdpTextFrame(42520, 170079, 680315, 141732, 1, 2)), placed.frames)
        assertEquals(listOf(OdpParagraphStyle(28000, true, 0x235d75), OdpParagraphStyle(18000, false, -1),
            OdpParagraphStyle(18000, false, -1)), placed.styles)
    }

    @Test fun placementRequiresCompleteOrderedBlockCoverage() {
        fun wire(first: Int): ByteArray = ByteArrayOutputStream().apply {
            DataOutputStream(this).use { output ->
                fun string(value: String) { val bytes = value.toByteArray(); output.writeInt(bytes.size); output.write(bytes) }
                output.writeBytes("ZFD4"); output.writeByte(0); string("ODP"); output.writeBoolean(false)
                output.writeInt(0); output.writeInt(1); string("One"); string("slide"); output.writeInt(1)
                string("paragraph"); string("Text"); output.writeInt(-1); output.writeInt(-1); output.writeInt(0)
                for (value in listOf(800000, 450000, 1, 0, 0, 200000, 80000, first, 1, 18000, 0, -1)) output.writeInt(value)
            }
        }.toByteArray()
        assertEquals(0, NativeDocuments.decode(wire(0)) { false }.sections.single().placement?.frames?.single()?.firstBlock)
        for (incomplete in listOf(wire(1), wire(0).dropLast(4).toByteArray(), wire(0) + 0)) {
            val failure = assertThrows(NativeDocuments.PreviewException::class.java) { NativeDocuments.decode(incomplete) { false } }
            assertEquals("MALFORMED", failure.code)
        }
    }
}
