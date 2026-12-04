package app.smallthingz.alldoc.engine

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private const val SPREADSHEET_NS = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
private const val PACKAGE_RELATIONSHIPS_NS = "http://schemas.openxmlformats.org/package/2006/relationships"
private const val OFFICE_RELATIONSHIPS_NS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"

private val landmarkColors = intArrayOf(
    0xFFDDEBFF.toInt(),
    0xFFFDE1CF.toInt(),
    0xFFD8F3DD.toInt(),
    0xFFF5DDF3.toInt(),
    0xFFFAEDBC.toInt(),
    0xFFCFEFEF.toInt(),
)

/** Returns the opaque ARGB fill at the given zero-based worksheet coordinates. */
internal fun populatedWorksheetLandmarkColor(row: Int, column: Int): Int =
    landmarkColors[populatedWorksheetLandmarkIndex(row, column)]

private fun populatedWorksheetLandmarkIndex(row: Int, column: Int): Int {
    // Mix both coordinates before reducing the hash to a palette index.
    var hash = (row * 0x9E3779B9.toInt()) xor column
    hash = (hash xor (hash ushr 16)) * 0x7FEB352D
    hash = (hash xor (hash ushr 15)) * 0x846CA68B.toInt()
    hash = hash xor (hash ushr 16)
    return (hash ushr 1) % landmarkColors.size
}

internal fun writePopulatedWorksheet(file: File, landmarks: Boolean = false) {
    ZipOutputStream(file.outputStream().buffered()).use { zip ->
        fun startPart(name: String) {
            // The Unix epoch maps to the earliest DOS ZIP date across time zones.
            zip.putNextEntry(ZipEntry(name).apply { time = 0L })
        }

        fun part(name: String, text: String) {
            startPart(name)
            zip.write(text.toByteArray())
            zip.closeEntry()
        }

        val stylesOverride = if (landmarks) {
            """<Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>"""
        } else ""
        part(
            "[Content_Types].xml",
            """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">""" +
                """<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>""" +
                """<Default Extension="xml" ContentType="application/xml"/>""" +
                """<Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>""" +
                """<Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>""" +
                stylesOverride + "</Types>",
        )
        part(
            "_rels/.rels",
            """<Relationships xmlns="$PACKAGE_RELATIONSHIPS_NS">""" +
                """<Relationship Id="rId1" Type="$OFFICE_RELATIONSHIPS_NS/officeDocument" Target="xl/workbook.xml"/>""" +
                "</Relationships>",
        )
        part(
            "xl/workbook.xml",
            """<workbook xmlns="$SPREADSHEET_NS" xmlns:r="$OFFICE_RELATIONSHIPS_NS">""" +
                """<sheets><sheet name="Data" sheetId="1" r:id="rId1"/></sheets></workbook>""",
        )
        val stylesRelationship = if (landmarks) {
            """<Relationship Id="rId2" Type="$OFFICE_RELATIONSHIPS_NS/styles" Target="styles.xml"/>"""
        } else ""
        part(
            "xl/_rels/workbook.xml.rels",
            """<Relationships xmlns="$PACKAGE_RELATIONSHIPS_NS">""" +
                """<Relationship Id="rId1" Type="$OFFICE_RELATIONSHIPS_NS/worksheet" Target="worksheets/sheet1.xml"/>""" +
                stylesRelationship + "</Relationships>",
        )
        if (landmarks) part("xl/styles.xml", populatedWorksheetStyles())

        startPart("xl/worksheets/sheet1.xml")
        val writer = zip.writer()
        writer.write("""<worksheet xmlns="$SPREADSHEET_NS"><sheetData>""")
        repeat(10001) { row ->
            writer.write("<row r=\"${row + 1}\">")
            repeat(12) { column ->
                // Cell style zero is the default. Palette styles start at one.
                val style = if (landmarks) " s=\"${populatedWorksheetLandmarkIndex(row, column) + 1}\"" else ""
                writer.write("<c r=\"${'A' + column}${row + 1}\"$style><v>${row * 12 + column}</v></c>")
            }
            writer.write("</row>")
        }
        writer.write("</sheetData></worksheet>")
        writer.flush()
        zip.closeEntry()
    }
}

private fun populatedWorksheetStyles(): String = buildString {
    append("""<styleSheet xmlns="$SPREADSHEET_NS">""")
    append("""<fonts count="1"><font><sz val="11"/><name val="Calibri"/></font></fonts>""")
    append("""<fills count="${landmarkColors.size + 2}">""")
    append("""<fill><patternFill patternType="none"/></fill>""")
    append("""<fill><patternFill patternType="gray125"/></fill>""")
    for (color in landmarkColors) {
        val rgb = color.toUInt().toString(16).uppercase()
        append("""<fill><patternFill patternType="solid"><fgColor rgb="$rgb"/></patternFill></fill>""")
    }
    append("</fills>")
    append("""<borders count="1"><border><left/><right/><top/><bottom/><diagonal/></border></borders>""")
    append("""<cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>""")
    append("""<cellXfs count="${landmarkColors.size + 1}">""")
    append("""<xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/>""")
    for (index in landmarkColors.indices) {
        append("""<xf numFmtId="0" fontId="0" fillId="${index + 2}" borderId="0" xfId="0" applyFill="1"/>""")
    }
    append("</cellXfs>")
    append("""<cellStyles count="1"><cellStyle name="Normal" xfId="0" builtinId="0"/></cellStyles>""")
    append("</styleSheet>")
}
