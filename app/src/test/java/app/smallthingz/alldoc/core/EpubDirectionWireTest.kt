package app.smallthingz.alldoc.core

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class EpubDirectionWireTest {
    @Test fun oldWireStaysUnstyledAndDirectionCanNestAtEqualBoundaries() {
        assertNull(decode(wire(1)).direction)
        assertNull(decode(wire(2)).direction)
        val direction = requireNotNull(decode(wire(3, listOf(Triple(0, 5, 4), Triple(0, 5, 1)))).direction)
        assertEquals(ParagraphDirection.RTL, direction.base)
        assertEquals(listOf(DirectionRun(0, 5, InlineDirection.OVERRIDE_RTL),
            DirectionRun(0, 5, InlineDirection.LTR)), direction.runs)
    }

    @Test fun crossingOrNonScalarDirectionRangesAreRejected() {
        for (runs in listOf(listOf(Triple(0, 4, 1), Triple(3, 5, 2)), listOf(Triple(2, 5, 1)),
            List(25) { Triple(0, 5, 1) }, listOf(Triple(0, 5, 5)))) {
            val failure = assertThrows(NativeDocuments.PreviewException::class.java) { decode(wire(3, runs)) }
            assertEquals("MALFORMED", failure.code)
        }
    }

    private fun decode(wire: ByteArray) = NativeDocuments.decode(wire) { false }.sections.single().blocks.single()

    private fun wire(version: Int, runs: List<Triple<Int, Int, Int>> = emptyList()): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { output ->
            fun text(value: String) {
                val bytes = value.toByteArray(Charsets.UTF_8)
                output.writeInt(bytes.size)
                output.write(bytes)
            }
            output.writeInt(0x5a464430 + version)
            output.writeByte(0)
            text("EPUB")
            output.writeBoolean(false)
            output.writeInt(0)
            output.writeInt(1)
            text("")
            text("document")
            output.writeInt(1)
            text("paragraph")
            text("A🌱BC")
            output.writeInt(-1)
            output.writeInt(-1)
            output.writeInt(0)
            if (version >= 2) output.writeInt(0)
            if (version == 3) {
                output.writeByte(2)
                output.writeInt(runs.size)
                for ((start, end, kind) in runs) {
                    output.writeInt(start)
                    output.writeInt(end)
                    output.writeByte(kind)
                }
            }
        }
        return buffer.toByteArray()
    }
}
