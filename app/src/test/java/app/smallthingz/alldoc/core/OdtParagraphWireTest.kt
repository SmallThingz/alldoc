package app.smallthingz.alldoc.core

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OdtParagraphWireTest {
    @Test fun paragraphStyleChangesNeitherCanonicalTextNorJson() {
        val plain = NativeDocuments.decode(wire(version = 1)) { false }
        val styled = NativeDocuments.decode(wire()) { false }
        val old = plain.sections.single().blocks.single()
        assertFalse(old.breakBeforePage)
        assertNull(old.textRgb)
        val paragraph = styled.sections.single().blocks.single()
        assertTrue(paragraph.breakBeforePage)
        assertEquals(0x235d75, requireNotNull(paragraph.textRgb))
        assertEquals(plain.toPlainText(), styled.toPlainText())
        assertEquals(plain.toJson(), styled.toJson())
    }

    @Test fun invalidParagraphStylesAndWrongFormatAreRejected() {
        for (input in listOf(wire(flag = 2), wire(rgb = -2), wire(rgb = 0x1000000),
                wire(format = "ODP"), wire(kind = "cell"), wire().dropLast(1).toByteArray())) {
            val failure = assertThrows(NativeDocuments.PreviewException::class.java) {
                NativeDocuments.decode(input) { false }
            }
            assertEquals("MALFORMED", failure.code)
        }
    }

    private fun wire(version: Int = 5, format: String = "ODT", kind: String = "heading",
        flag: Int = 1, rgb: Int = 0x235d75): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output ->
            fun text(value: String) {
                val utf8 = value.toByteArray(Charsets.UTF_8)
                output.writeInt(utf8.size)
                output.write(utf8)
            }
            output.writeInt(0x5a464430 + version)
            output.writeByte(0)
            text(format)
            output.writeBoolean(false)
            output.writeInt(0)
            output.writeInt(1)
            text("Document")
            text("document")
            output.writeInt(1)
            text(kind)
            text("Café 🌱")
            output.writeInt(if (kind == "cell") 0 else -1)
            output.writeInt(if (kind == "cell") 0 else -1)
            output.writeInt(if (kind == "heading") 1 else 0)
            if (version == 5) {
                output.writeByte(flag)
                output.writeInt(rgb)
            }
        }
        return bytes.toByteArray()
    }
}
