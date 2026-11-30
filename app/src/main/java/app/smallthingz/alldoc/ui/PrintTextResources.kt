package app.smallthingz.alldoc.ui

import java.io.OutputStream
import java.math.BigDecimal

internal sealed interface PrintFontResource {
    val cids: List<PrintCid>
    val objectCount: Int
    val budget: Long
    fun write(first: Int, output: OutputStream, start: (Int) -> Unit, check: () -> Unit)
}


/** A single static TrueType subset produced from the visible words of this printed page. */
internal class PrintFontSubset(
    val sfnt: ByteArray,
    val postScriptName: String,
    val bounds: IntArray,
    val ascent: Int,
    val descent: Int,
    val capHeight: Int,
    val flags: Int,
    override val cids: List<PrintCid>,
) : PrintFontResource {
    override val objectCount get() = 6
    override val budget get() = 4096L + sfnt.size + cids.size * 128L
    init {
        require(sfnt.size in 12..2_097_152 && sfnt[0] == 0.toByte() && sfnt[1] == 1.toByte() && sfnt[2] == 0.toByte() && sfnt[3] == 0.toByte())
        require(postScriptName.matches(Regex("[A-Z]{6}\\+[A-Za-z0-9_-]{1,63}")))
        require(bounds.size == 4 && bounds.all { it in -32768..32767 } && bounds[0] < bounds[2] && bounds[1] < bounds[3])
        require(ascent in 1..32767 && descent in -32768..0 && capHeight in 1..32767 && flags in setOf(32, 33, 34, 35))
        require(cids.size in 1..4096)
    }

    /** Emits six consecutive indirect objects. CID zero remains reserved for .notdef. */
    override fun write(first: Int, output: OutputStream, start: (Int) -> Unit, check: () -> Unit) {
        fun ascii(text: String) = output.write(text.toByteArray(Charsets.US_ASCII))
        fun obj(offset: Int, body: String) {
            start(first + offset)
            ascii("$body\nendobj\n")
        }
        fun stream(offset: Int, bytes: ByteArray, properties: String = "") {
            start(first + offset)
            ascii("<< /Length ${bytes.size} $properties >>\nstream\n")
            for (at in bytes.indices step 65536) {
                check()
                output.write(bytes, at, minOf(65536, bytes.size - at))
            }
            ascii("\nendstream\nendobj\n")
        }
        val system = "<< /Registry (Adobe) /Ordering (Identity) /Supplement 0 >>"
        obj(0, "<< /Type /Font /Subtype /Type0 /BaseFont /$postScriptName /Encoding /Identity-H /DescendantFonts [${first + 1} 0 R] /ToUnicode ${first + 5} 0 R >>")
        val widths = cids.joinToString(" ") { it.width.toString() }
        obj(1, "<< /Type /Font /Subtype /CIDFontType2 /BaseFont /$postScriptName /CIDSystemInfo $system /FontDescriptor ${first + 2} 0 R /W [1 [$widths]] /CIDToGIDMap ${first + 4} 0 R >>")
        obj(2, "<< /Type /FontDescriptor /FontName /$postScriptName /Flags $flags /FontBBox [${bounds.joinToString(" ")}] /ItalicAngle 0 /Ascent $ascent /Descent $descent /CapHeight $capHeight /StemV 80 /FontFile2 ${first + 3} 0 R >>")
        stream(3, sfnt, "/Length1 ${sfnt.size}")
        val map = ByteArray((1 + cids.size) * 2)
        cids.forEachIndexed { index, cid ->
            val offset = (index + 1) * 2
            map[offset] = (cid.gid ushr 8).toByte()
            map[offset + 1] = cid.gid.toByte()
        }
        stream(4, map)
        stream(5, unicodeMap(cids, 4, check).toByteArray(Charsets.US_ASCII))
    }
}

private fun unicodeMap(cids: List<PrintCid>, digits: Int, check: () -> Unit) = buildString {
    append("/CIDInit /ProcSet findresource begin\n12 dict begin\nbegincmap\n/CIDSystemInfo << /Registry (Adobe) /Ordering (UCS) /Supplement 0 >> def\n/CMapName /AllDocUnicode def\n/CMapType 2 def\n1 begincodespacerange\n<${"0".repeat(digits)}> <${"F".repeat(digits)}>\nendcodespacerange\n")
    var index = 0
    while (index < cids.size) {
        check()
        val end = minOf(index + 100, cids.size)
        append("${end - index} beginbfchar\n")
        while (index < end) {
            val label = cids[index].text
            append('<').append((index + 1).toString(16).padStart(digits, '0')).append("> <")
            label.forEach { append(it.code.toString(16).padStart(4, '0')) }
            append(">\n")
            index++
        }
        append("endbfchar\n")
    }
    append("endcmap\nCMapName currentdict /CMap defineresource pop\nend\nend\n")
}

/** PDF numbers exclude exponent notation. Preserve the shortest round-tripping representation. */
private fun outlineNumber(value: Double): String {
    if (value == 0.0) return "0"
    val shortest = value.toString()
    return if ('E' in shortest) BigDecimal(shortest).toPlainString() else shortest.removeSuffix(".0")
}

internal data class PrintOutlineEntry(val gid: Int, val text: String, val advance: Double, val bounds: DoubleArray, val commands: String)

/** Read only typed, closed monochrome contours. Check extrema of each curve against its declared ink box. */
internal fun readPrintOutline(gid: Int, advance: Double, text: String, bounds: DoubleArray, count: Int,
    opcode: () -> Int, coordinate: () -> Double, check: () -> Unit): PrintOutlineEntry {
    if (count == 0) {
        require(text == " " && bounds.all { it == 0.0 })
        return PrintOutlineEntry(gid, text, advance, bounds, "")
    }
    require(text != " " && bounds[0] < bounds[2] && bounds[1] < bounds[3])
    val current = DoubleArray(2)
    var open = false
    var segments = 0
    val low = doubleArrayOf(Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY)
    val high = doubleArrayOf(Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY)
    fun inside(axis: Int, v: Double) {
        low[axis] = minOf(low[axis],v)
        high[axis] = maxOf(high[axis],v)
        // Native transmits f32 curve extrema; permit one f32 rounding unit on the reported edges.
        val lo = bounds[axis].toFloat(); val hi = bounds[axis + 2].toFloat()
        require(v >= java.lang.Math.nextDown(lo).toDouble() && v <= java.lang.Math.nextUp(hi).toDouble())
    }
    fun cubic(axis: Int, a: Double, b: Double, c: Double, d: Double) {
        inside(axis, d)
        val qa = -a + 3*b - 3*c + d; val qb = 2*(a - 2*b + c); val qc = b-a
        fun root(t: Double) {
            if (t > 0 && t < 1) {
                val u = 1-t
                inside(axis, ((u*a + 3*t*b)*u + 3*t*t*c)*u + t*t*t*d)
            }
        }
        if (qa == 0.0) { if (qb != 0.0) root(-qc/qb); return }
        val disc = qb*qb - 4*qa*qc
        if (disc < 0.0) return
        val stable = -0.5*(qb + java.lang.Math.copySign(kotlin.math.sqrt(disc), qb))
        if (stable == 0.0) root(-qb/(2*qa)) else { root(stable/qa); root(qc/stable) }
    }
    val commands = buildString {
        repeat(count) {
            check()
            val op = opcode()
            require(op in 0..4 && ((op == 0) != open))
            if (op == 4) {
                require(segments > 0); append("h\n"); open = false
            } else {
                val points = DoubleArray(if (op < 2) 2 else if (op == 2) 4 else 6) { coordinate() }
                val curve = if (op == 2) DoubleArray(6) { i ->
                    val axis = i % 2; val end = points[2 + axis]; val control = points[axis]
                    when (i / 2) { 0 -> current[axis] + (control-current[axis])*2/3; 1 -> end + (control-end)*2/3; else -> end }
                } else points
                for (axis in 0..1) {
                    val end = curve[curve.size - 2 + axis]
                    if (op >= 2) cubic(axis,current[axis],curve[axis],curve[2+axis],end) else inside(axis,end)
                    current[axis] = end
                }
                for (v in curve) append(outlineNumber(v)).append(' ')
                append(if (op == 0) "m\n" else if (op == 1) "l\n" else "c\n")
                if (op == 0) { open = true; segments = 0 } else segments++
            }
        }
        require(!open)
        for (axis in 0..1) {
            require(low[axis] < high[axis])
            require(kotlin.math.abs(low[axis] - bounds[axis]) <= java.lang.Math.ulp(bounds[axis].toFloat()))
            require(kotlin.math.abs(high[axis] - bounds[axis+2]) <= java.lang.Math.ulp(bounds[axis+2].toFloat()))
        }
        append("f\n")
    }
    // Use the outward union for CharProc d1, FontBBox and page placement, including an inward-rounded wire edge.
    val enclosure = doubleArrayOf(minOf(low[0], bounds[0]), minOf(low[1], bounds[1]),
        maxOf(high[0], bounds[2]), maxOf(high[1], bounds[3]))
    return PrintOutlineEntry(gid, text, advance, enclosure, commands)
}

internal class PrintOutlineFont(val em: Int, val ascent: Double, val descent: Double, val cap: Double,
    private val entries: List<PrintOutlineEntry>) : PrintFontResource {
    override val cids = entries.map { PrintCid(it.gid, kotlin.math.round(it.advance * 1000 / em).toInt(), it.text) }
    override val objectCount get() = 3 + entries.size
    override val budget = 4096L + entries.sumOf { 512L + it.commands.length }
    init { require(entries.any { it.commands.isNotEmpty() } && entries.map { it.gid to it.text }.distinct().size == entries.size) }

    fun checkPlacement(glyph: PrintGlyph, width: Float, height: Float) {
        require(glyph.size in 0.1f..1000f)
        val entry = entries[glyph.cid-1]
        if (entry.commands.isEmpty()) return
        val b = entry.bounds; val k = glyph.size.toDouble()/em
        require(glyph.x + k*b[0] >= 0 && glyph.x + k*b[2] <= width &&
            glyph.baseline - k*b[3] >= 0 && glyph.baseline - k*b[1] <= height)
    }

    override fun write(first: Int, output: OutputStream, start: (Int) -> Unit, check: () -> Unit) {
        fun emit(text: String) = output.write(text.toByteArray(Charsets.US_ASCII))
        fun obj(id: Int, body: String) { start(id); emit("$body\nendobj\n") }
        fun stream(id: Int, value: String) { start(id); emit("<< /Length ${value.length} >>\nstream\n"); emit(value); emit("\nendstream\nendobj\n") }
        val painted = entries.filter { it.commands.isNotEmpty() }
        val box = DoubleArray(4) { i -> if (i < 2) painted.minOf { it.bounds[i] } else painted.maxOf { it.bounds[i] } }
        fun roundedBox(values: DoubleArray, scale: Double) = values.mapIndexed { i, n ->
            (if (i < 2) kotlin.math.floor(n*scale) else kotlin.math.ceil(n*scale)).toLong()
        }.joinToString(" ")
        val inv = outlineNumber(1.0 / em)
        // Retain truthful simple glyph names where possible; some PDF readers use them for metrics.
        val uniqueLabels = entries.groupingBy { it.text }.eachCount()
        fun name(i: Int): String {
            val label = entries[i].text
            if (uniqueLabels[label] == 1 && label.length == 1) {
                if (label[0] in 'a'..'z' || label[0] in 'A'..'Z') return label
                if (label == " ") return "space"
            }
            return "g${i+1}"
        }
        val names = entries.indices.joinToString(" ") { "/${name(it)}" }
        val procs = entries.indices.joinToString(" ") { "/${name(it)} ${first+3+it} 0 R" }
        val widths = entries.joinToString(" ") { outlineNumber(it.advance) }
        obj(first,"<< /Type /Font /Subtype /Type3 /FontBBox [${roundedBox(box,1.0)}] /FontMatrix [$inv 0 0 $inv 0 0] /CharProcs << $procs >> /Encoding << /Type /Encoding /Differences [1 $names] >> /FirstChar 1 /LastChar ${entries.size} /Widths [$widths] /Resources << >> /ToUnicode ${first+2} 0 R /FontDescriptor ${first+1} 0 R >>")
        fun metric(n: Double) = outlineNumber(n*1000/em)
        obj(first+1,"<< /Type /FontDescriptor /FontName /AllDocOutline$first /Flags 32 /FontBBox [${roundedBox(box,1000.0/em)}] /ItalicAngle 0 /CapHeight ${metric(cap)} /Ascent ${metric(ascent)} /Descent ${metric(descent)} /StemV 0 >>")
        stream(first+2,unicodeMap(cids,2,check))
        entries.forEachIndexed { i,g -> check(); stream(first+3+i,"${outlineNumber(g.advance)} 0 ${roundedBox(g.bounds,1.0)} d1\n${g.commands}") }
    }
}

internal data class PrintCid(val gid: Int, val width: Int, val text: String) {
    init {
        require(gid in 1..65535 && width in 0..32767 && text.length in 1..8)
        require(text.codePoints().allMatch { it >= 32 && it !in 0x7f..0x9f && it !in 0xd800..0xdfff })
    }
}

/** Coordinates use the Word page's top-left origin. The final image matrix maps that same page. */
internal data class PrintGlyph(val font: Int, val cid: Int, val x: Float, val baseline: Float, val size: Float, val continuesRun: Boolean = false)

internal class PrintTextLayer(val width: Float, val height: Float, val fonts: List<PrintFontResource>,
    private val glyphs: List<PrintGlyph>) {
    init {
        require(width.isFinite() && height.isFinite() && width > 0f && height > 0f)
        require(fonts.size in 1..8 && glyphs.size in 1..4096)
        val used = fonts.map { BooleanArray(it.cids.size) }
        for (glyph in glyphs) {
            require(glyph.font in fonts.indices && glyph.cid in 1..fonts[glyph.font].cids.size)
            require(glyph.x in 0f..width && glyph.baseline in 0f..height && glyph.size.isFinite() && glyph.size > 0f)
            (fonts[glyph.font] as? PrintOutlineFont)?.checkPlacement(glyph, width, height)
            used[glyph.font][glyph.cid - 1] = true
        }
        require(used.all { table -> table.all { it } })
    }

    // Upper bound on this page's additional objects, map entries and positioned commands.
    fun serializedBudget(): Long = 4096L + glyphs.size * 256L + fonts.sumOf { it.budget }

    val usesOutlines = fonts.any { it is PrintOutlineFont }

    fun pageCommands(image: String, w: String, h: String, x: String, y: String, check: () -> Unit): String {
        val positioned = commands(w, h, x, y, check)
        return if (usesOutlines) "q\n$x $y $w $h re W n\n" + positioned + "Q\n" + image else image + positioned
    }

    /** Image and text use the identical rounded page placement supplied by the streaming writer. */
    fun commands(imageWidth: String, imageHeight: String, x: String, y: String, check: () -> Unit): String {
        val nx = imageWidth.toDouble() / width
        val ny = imageHeight.toDouble() / height
        val number = java.text.DecimalFormat("0.########", java.text.DecimalFormatSymbols(java.util.Locale.ROOT))
        return buildString {
            append("q ${number.format(nx)} 0 0 ${number.format(ny)} $x $y cm\n")
            append("BT\n3 Tr\n")
            var lastFont = -1
            var lastSize = 0f
            var index = 0
            while (index < glyphs.size) {
                check()
                var glyph = glyphs[index++]
                if (glyph.font != lastFont || glyph.size != lastSize) {
                    if (usesOutlines && glyph.font != lastFont) append(if (fonts[glyph.font] is PrintOutlineFont) "0 Tr\n" else "3 Tr\n")
                    append("/F${glyph.font} ${number.format(glyph.size)} Tf\n")
                    lastFont = glyph.font
                    lastSize = glyph.size
                }
                append("1 0 0 1 ${number.format(glyph.x)} ${number.format(height.toDouble() - glyph.baseline)} Tm ")
                val outline = fonts[glyph.font] is PrintOutlineFont
                val firstCid = glyph.cid.toString(16).padStart(if (outline) 2 else 4, '0')
                var grouped = false
                while (!outline && index < glyphs.size) {
                    val next = glyphs[index]
                    if (!next.continuesRun || next.font != glyph.font || next.size != glyph.size ||
                        next.baseline != glyph.baseline || next.x <= glyph.x) break
                    val width = fonts[glyph.font].cids[glyph.cid - 1].width
                    val adjust = width - (next.x.toDouble() - glyph.x) * 1000 / glyph.size
                    // Reset the absolute matrix for extreme spacing rather than emit a large relative shift.
                    if (kotlin.math.abs(adjust) > 32767) break
                    check()
                    if (!grouped) append("[<$firstCid>")
                    if (adjust != 0.0) append(' ').append(number.format(adjust))
                    append(" <").append(next.cid.toString(16).padStart(4, '0')).append('>')
                    grouped = true
                    glyph = next
                    index++
                }
                if (grouped) append("] TJ\n") else append("<$firstCid> Tj\n")
            }
            append("ET\nQ\n")
        }
    }
}
