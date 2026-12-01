package app.smallthingz.alldoc.ui

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale

/** Embedded vector marks test PDF text mapping, not a device font, shaping, or emoji artwork. */
internal object Type3UnicodePdfFixture {
    const val FIRST = "AllDoc e\u0301 \uD83D\uDE00"
    const val SECOND = "B \u05D0\u05D1 C"
    const val EXCLUDED = "Excluded"
    const val EXPECTED = FIRST + "\n" + SECOND
    // PDF page 600x840; FontMatrix .001, size24, advance600 => 14.4pt per code.
    // Ink bbox [40,0,500,700] => top83.2/bottom100, then top123.2/bottom140.
    const val START_X = 79.2f / 600f // Interior of the six-code AllDoc seed.
    const val START_Y = 91.6f / 840f
    const val STOP_X = 123.4f / 600f // 1pt beyond the final C advance, not a measured backend endpoint.
    const val STOP_Y = 131.6f / 840f

    fun write(output: File) {
        // Visual second line is B + bet + alef + C. PDFium's bidi text reconstruction
        // must recover the independently authored logical SECOND; do not sort/repair its result.
        val lines = listOf("416C6C446F6320802081", "422083822043", "4578636C75646564")
        val codes = lines.flatMap { line -> line.chunked(2).map { it.toInt(16) } }.distinct().sorted()
        fun hex(value: Int) = String.format(Locale.ROOT, "%02X", value)
        fun unicode(code: Int): String = when (code) {
            0x80 -> "00650301" // One PDF character code maps to decomposed e + acute.
            0x81 -> "D83DDE00" // UTF-16BE surrogate pair for U+1F600.
            0x82 -> "05D0"
            0x83 -> "05D1"
            else -> String.format(Locale.ROOT, "%04X", code)
        }
        val cmap = "/CIDInit /ProcSet findresource begin\n12 dict begin\nbegincmap\n" +
            "/CIDSystemInfo << /Registry (AllDoc) /Ordering (Type3Fixture) /Supplement 0 >> def\n" +
            "/CMapName /AllDocType3Unicode def\n/CMapType 2 def\n" +
            "1 begincodespacerange\n<00> <FF>\nendcodespacerange\n" +
            "${codes.size} beginbfchar\n" + codes.joinToString("\n") { "<${hex(it)}> <${unicode(it)}>" } +
            "\nendbfchar\nendcmap\nCMapName currentdict /CMap defineresource pop\nend\nend\n"
        val content = "1 g 0 0 600 840 re f\n0 g\n" + lines.mapIndexed { index, line ->
            "BT /F1 24 Tf 1 0 0 1 36 ${listOf(740, 700, 620)[index]} Tm <$line> Tj ET\n"
        }.joinToString("")
        fun stream(value: String): String {
            require(value.all { it.code in 0..127 })
            return "<< /Length ${value.toByteArray(Charsets.US_ASCII).size} >>\nstream\n${value}endstream"
        }
        val procs = codes.map { code ->
            if (code == 32) stream("600 0 d0\n")
            else stream("600 0 40 0 500 700 d1\n40 0 80 700 re f\n" +
                "40 0 460 80 re f\n40 620 460 80 re f\n${160 + code % 4 * 70} 180 40 300 re f\n")
        }
        val objects = listOf(
            "<< /Type /Catalog /Pages 2 0 R >>",
            "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 600 840] " +
                "/Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>",
            "<< /Type /Font /Subtype /Type3 /Name /F1 /FontBBox [0 0 600 700] " +
                "/FontMatrix [0.001 0 0 0.001 0 0] /FirstChar 32 /LastChar 131 " +
                "/Widths [${(32..131).joinToString(" ") { "600" }}] " +
                "/Encoding << /Type /Encoding /Differences [${codes.joinToString(" ") { "$it /g${hex(it)}" }}] >> " +
                "/CharProcs << ${codes.mapIndexed { i, c -> "/g${hex(c)} ${7 + i} 0 R" }.joinToString(" ")} >> " +
                "/Resources << >> /ToUnicode 6 0 R >>",
            stream(content), stream(cmap)
        ) + procs
        val bytes = ByteArrayOutputStream()
        fun append(value: String) { bytes.write(value.toByteArray(Charsets.US_ASCII)) }
        append("%PDF-1.4\n%AllDoc-owned-Type3-mapping-fixture\n")
        val offsets = objects.mapIndexed { i, body ->
            val offset = bytes.size()
            append("${i + 1} 0 obj\n$body\nendobj\n")
            offset
        }
        val xref = bytes.size()
        append("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n")
        offsets.forEach { append(String.format(Locale.ROOT, "%010d 00000 n \n", it)) }
        append("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n")
        output.outputStream().use { it.write(bytes.toByteArray()) }
    }
}
