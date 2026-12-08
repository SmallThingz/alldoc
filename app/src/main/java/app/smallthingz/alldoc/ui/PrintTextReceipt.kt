package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.render.RenderProcess
import java.io.DataInputStream

/** Per-page, per-worker receipt. Pixel witnesses refer to the caller's final scaled bitmap. */
internal object PrintTextReceipt {
    const val LIMIT = RenderProcess.PRINT_TEXT_RECEIPT_LIMIT

    fun read(bytes: ByteArray, page: Int, rasterWidth: Int, rasterHeight: Int, monochrome: Boolean, pixel: (Int, Int) -> Int, check: () -> Unit): PrintTextLayer? {
        require(bytes.size in 1..LIMIT)
        val input = DataInputStream(bytes.inputStream())
        val version = input.readInt()
        require((version == 0x57505431 || version == 0x57505432 || version == 0x57505433) && input.readInt() == page)
        require(input.readInt() == rasterWidth && input.readInt() == rasterHeight)
        val width = input.readFloat()
        val height = input.readFloat()
        val paper = input.readInt()
        require(paper in 0..0xffffff)
        fun flattened(argb: Int): Int {
            val alpha = argb ushr 24
            val gray = (54 * (argb ushr 16 and 255) + 183 * (argb ushr 8 and 255) + 19 * (argb and 255)) ushr 8
            var result = 0
            for (shift in intArrayOf(16, 8, 0)) {
                val color = if (monochrome) gray else argb ushr shift and 255
                result = result shl 8 or ((color * alpha + 255 * (255 - alpha) + 127) / 255)
            }
            return result
        }
        val background = flattened(paper or (255 shl 24))
        val witnesses = input.readInt().also { require(it in 1..4096) }
        repeat(witnesses) {
            check()
            val x = input.readUnsignedShort()
            val y = input.readUnsignedShort()
            require(x < rasterWidth && y < rasterHeight)
            if (flattened(pixel(x, y)) == background) return null
        }
        fun ascii(length: Int): String {
            val data = ByteArray(length)
            input.readFully(data)
            require(data.all { it in 32..126 })
            return data.toString(Charsets.US_ASCII)
        }
        fun label(): String = CharArray(input.readUnsignedByte().also { require(it in 1..8) }) { input.readChar() }.concatToString()
        var remainingCommands = 65536
        val fonts = List<PrintFontResource>(input.readUnsignedByte().also { require(it in 1..8) }) {
            check()
            if (version == 0x57505433) {
                when (input.readUnsignedByte()) {
                    0 -> Unit
                    1 -> {
                        val em = input.readUnsignedShort().also { require(it in 16..16384) }
                        fun units() = input.readFloat().also { require(it in -131072f..131072f) }.toDouble()
                        val ascent = units().also { require(it > 0) }
                        val descent = units().also { require(it <= 0) }
                        val cap = units().also { require(it > 0) }
                        val entries = List(input.readUnsignedByte().also { require(it > 0) }) {
                            check()
                            val gid = input.readUnsignedShort().also { require(it > 0) }
                            val advance = units().also { require(it >= 0) }
                            val text = label()
                            val box = DoubleArray(4) { units() }
                            val count = input.readUnsignedShort().also { require(it <= minOf(remainingCommands, 512)) }
                            remainingCommands -= count
                            readPrintOutline(gid, advance, text, box, count, input::readUnsignedByte, ::units, check)
                        }
                        return@List PrintOutlineFont(em, ascent, descent, cap, entries)
                    }
                    else -> throw IllegalArgumentException("Unknown print font resource")
                }
            }
            val name = ascii(input.readUnsignedByte().also { require(it in 8..70) })
            val bounds = IntArray(4) { input.readShort().toInt() }
            val ascent = input.readShort().toInt()
            val descent = input.readShort().toInt()
            val cap = input.readShort().toInt()
            val flags = input.readUnsignedByte()
            val font = ByteArray(input.readInt().also { require(it in 12..2_097_152 && it <= input.available()) })
            input.readFully(font)
            val cids = List(input.readUnsignedShort().also { require(it in 1..4096) }) {
                val gid = input.readUnsignedShort(); val advance = input.readUnsignedShort()
                val label = label()
                PrintCid(gid, advance, label)
            }
            PrintFontSubset(font, name, bounds, ascent, descent, cap, flags, cids)
        }
        val glyphs = List(input.readUnsignedShort().also { require(it in witnesses..4096) }) {
            val tag = input.readUnsignedByte()
            val continues = version >= 0x57505432 && tag and 0x80 != 0
            require(it != 0 || !continues)
            val font = if (continues) tag xor 0x80 else tag
            PrintGlyph(font, input.readUnsignedShort(), input.readFloat(), input.readFloat(), input.readFloat(), continues)
        }
        require(input.read() == -1)
        val layer = PrintTextLayer(width, height, fonts, glyphs)
        if (version == 0x57505433) {
            // Each nonspace occurrence has one final-raster witness, including a multi-scalar ligature.
            require(glyphs.count { fonts[it.font].cids[it.cid - 1].text != " " } == witnesses)
        }
        return layer
    }
}
