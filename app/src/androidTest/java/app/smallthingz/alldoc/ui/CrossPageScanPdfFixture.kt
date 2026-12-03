package app.smallthingz.alldoc.ui

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale

/** Three physical pages. The tall last page leaves runway beyond the Hebrew stop. Text and the decoded four RGB samples are authored here. */
internal object CrossPageScanPdfFixture {
    // Top-origin PDF points. 24 pt font, 600-unit advance, ink y = baseline .. baseline + 16.8.
    const val ALPHA_X = 125f + 7.5f * 14.4f
    const val ALPHA_Y = 200f - 8.4f
    // The logical stop is the left edge of visual bet. Keep the hit inside its advance.
    const val STOP_X = 280f + 1f
    const val LAST_HEIGHT = 2400
    const val STOP_BASELINE = 700
    const val EXCLUDED_BASELINE = 820
    const val STOP_Y = STOP_BASELINE - 8.4f

    fun write(file: File) {
        fun hex(code: Int) = String.format(Locale.ROOT, "%02X", code)
        fun ascii(text: String) = text.map { hex(it.code) }.joinToString("")
        val first = ascii("SKIP Alpha Omega")
        val hebrew = "8382" // Visual bet, alef. ToUnicode maps single codes, never a reversed word.
        val excluded = ascii("Excluded")
        val codes = (first + hebrew + excluded).chunked(2).map { it.toInt(16) }.distinct().sorted()
        fun stream(content: String, dictionary: String = ""): String {
            require(content.all { it.code < 128 })
            return "<< $dictionary /Length ${content.length} >>\nstream\n$content\nendstream"
        }
        fun page(resources: String, contents: Int, height: Int = 840) = "<< /Type /Page /Parent 2 0 R " +
            "/MediaBox [0 0 600 $height] /Resources << $resources >> /Contents $contents 0 R >>"
        fun line(x: Int, y: Int, codesHex: String) = "BT /F1 24 Tf 1 0 0 1 $x $y Tm <$codesHex> Tj ET\n"
        val cmap = "/CIDInit /ProcSet findresource begin\n12 dict begin\nbegincmap\n" +
            "/CIDSystemInfo << /Registry (AllDoc) /Ordering (ScanPinch) /Supplement 0 >> def\n" +
            "/CMapName /ScanPinch def /CMapType 2 def\n1 begincodespacerange\n<00> <FF>\nendcodespacerange\n" +
            "${codes.size} beginbfchar\n" + codes.joinToString("\n") {
                val unicode = when (it) { 0x82 -> "05D0"; 0x83 -> "05D1"; else -> "00${hex(it)}" }
                "<${hex(it)}> <$unicode>"
            } + "\nendbfchar\nendcmap\nCMapName currentdict /CMap defineresource pop\nend\nend\n"
        val font = "<< /Type /Font /Subtype /Type3 /Name /F1 /FontBBox [0 0 600 700] " +
            "/FontMatrix [.001 0 0 .001 0 0] /FirstChar 32 /LastChar 131 " +
            "/Widths [${(32..131).joinToString(" ") { "600" }}] " +
            "/Encoding << /Type /Encoding /Differences [${codes.joinToString(" ") { "$it /g${hex(it)}" }}] >> " +
            "/CharProcs << ${codes.mapIndexed { i, c -> "/g${hex(c)} ${12 + i} 0 R" }.joinToString(" ")} >> " +
            "/Resources << >> /ToUnicode 11 0 R >>"
        val textResources = "/Font << /F1 10 0 R >>"
        val objects = listOf(
            "<< /Type /Catalog /Pages 2 0 R >>", "<< /Type /Pages /Kids [3 0 R 4 0 R 5 0 R] /Count 3 >>",
            page(textResources, 6), page("/XObject << /Scan 9 0 R >>", 7), page(textResources, 8, LAST_HEIGHT),
            stream(line(125, 640, first)), stream("q 600 0 0 840 0 0 cm /Scan Do Q"),
            stream(line(280, LAST_HEIGHT - STOP_BASELINE, hebrew) + line(280, LAST_HEIGHT - EXCLUDED_BASELINE, excluded)),
            stream("CC2233226699448855CCAA44>", "/Type /XObject /Subtype /Image /Width 2 /Height 2 " +
                "/ColorSpace /DeviceRGB /BitsPerComponent 8 /Interpolate false /Filter /ASCIIHexDecode"),
            font, stream(cmap),
        ) + codes.map { code ->
            if (code == 32) stream("600 0 d0")
            else stream("600 0 40 0 500 700 d1\n40 0 100 700 re f\n40 0 460 100 re f\n" +
                "40 600 460 100 re f\n${160 + code % 4 * 70} 180 50 300 re f")
        }
        val pdf = ByteArrayOutputStream()
        fun append(value: String) = pdf.write(value.toByteArray(Charsets.US_ASCII))
        append("%PDF-1.4\n%AllDoc-Type3-scan-pinch\n")
        val offsets = objects.mapIndexed { i, body ->
            pdf.size().also { append("${i + 1} 0 obj\n$body\nendobj\n") }
        }
        val xref = pdf.size()
        append("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n")
        offsets.forEach { append(String.format(Locale.ROOT, "%010d 00000 n \n", it)) }
        append("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n")
        file.outputStream().use { pdf.writeTo(it) }
    }
}
