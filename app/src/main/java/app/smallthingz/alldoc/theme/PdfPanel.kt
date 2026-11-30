package app.smallthingz.alldoc.theme

import kotlin.math.abs

/** An inferred complex panel for adaptive PDF display. Bounds use complete-page sample cells. */
internal class PdfPanel(val left: Int, val top: Int, val right: Int, val bottom: Int, private val ground: Int) {
    /** Classify surrounding real pixels, excluding just this rectangle from ordinary tile statistics. */
    fun exclude(topOfBand: Int, rows: Int, width: Int, skipped: LongArray, known: LongArray): Boolean {
        val start = maxOf(top, topOfBand)
        val end = minOf(bottom, topOfBand + rows)
        for (y in start until end) {
            val offset = (y - topOfBand) * width
            markBits(skipped, offset + left, offset + right)
            markBits(known, offset + left, offset + right, false)
        }
        return start < end
    }

    /** Inspect original output samples in the one-cell fringe before any backdrop ink is changed. */
    fun markRow(mask: LongArray, pixels: IntArray, offset: Int, pageX: IntArray, sampleY: Int, columns: IntRange) {
        if (sampleY !in top - 1..bottom) return
        for (x in columns) {
            val sx = pageX[x]
            val color = pixels[offset + x]
            if (color ushr 24 == 255 && (sx > left && sx < right - 1 && sampleY > top && sampleY < bottom - 1 ||
                !sheet(color) && edge(color, ground))) {
                val i = offset + x
                mask[i ushr 6] = mask[i ushr 6] or (1L shl (i and 63))
            }
        }
    }

    fun columns(pageX: IntArray): IntRange {
        val first = pageX.indexOfFirst { it >= left - 1 }
        return if (first < 0) IntRange.EMPTY else first..pageX.indexOfLast { it <= right }
    }

    /** Collect only row extents during the existing bounded bitmap scan. Any translucent sample disables inference. */
    class Probe(private val width: Int, height: Int, private val cover: Boolean = false) {
        private val left = IntArray(height)
        private val right = IntArray(height)
        private var opaque = true

        fun scan(pixels: IntArray, top: Int, rows: Int, checkCancelled: () -> Unit) {
            if (!opaque) return
            for (row in 0 until rows) {
                checkCancelled()
                var first = width
                var end = 0
                for (x in 0 until width) {
                    val color = pixels[row * width + x]
                    if (color ushr 24 != 255) { opaque = false; return }
                    if (!sheet(color)) {
                        if (first == width) first = x
                        end = x + 1
                    }
                }
                left[top + row] = first
                right[top + row] = end
            }
        }

        fun finish(scratch: IntArray, theme: PixelTheme, checkCancelled: () -> Unit,
            readCrop: (Int, Int, Int, Int, IntArray) -> Unit): PdfPanel? {
            if (!opaque) return null
            var remaining = scratch.size
            var found: PdfPanel? = null
            var y = 0
            while (y < left.size) {
                checkCancelled()
                if (left[y] == width) { y++; continue }
                val start = y
                while (y < left.size && left[y] != width) y++
                val h = y - start
                if (start == 0 || y == left.size || h < 64) continue
                val x = left[start + 1]
                val end = right[start + 1]
                val w = end - x
                if (x == 0 || end == width || w < 64) continue
                if ((start + 1 until y - 1).any { left[it] != x || right[it] != end }) continue
                // A cover may sample a corner as paper. Every noncorner side still has to be present.
                val cornerInset = if (cover) 1 else 0
                if (left[start] !in x..x + cornerInset || right[start] !in end - cornerInset..end ||
                    left[y - 1] !in x..x + cornerInset || right[y - 1] !in end - cornerInset..end) continue
                if (w * h > remaining) return null
                remaining -= w * h
                readCrop(x, start, w, h, scratch)
                if (cover && (1 until w - 1).any { sheet(scratch[it]) || sheet(scratch[(h - 1) * w + it]) }) continue
                val ground = scratch[w + 1]
                if (closedRim(scratch, w, h, ground, checkCancelled) &&
                    theme.tile(scratch, w, 0, 0, w, h) == PixelTheme.Tile.KEEP) {
                    if (found != null) return null
                    found = PdfPanel(x, start, end, y, ground)
                }
            }
            return found
        }
    }

    companion object {
        private fun sheet(color: Int): Boolean {
            val b = color and 255
            return color ushr 24 == 255 && b >= 245 && (color ushr 8 and 255) == b && (color ushr 16 and 255) == b
        }

        private fun sameTint(color: Int, ground: Int): Boolean {
            val d = (color and 255) - (ground and 255)
            return color ushr 24 == 255 && abs(d) <= 1 &&
                (color ushr 16 and 255) - (ground ushr 16 and 255) == d && (color ushr 8 and 255) - (ground ushr 8 and 255) == d
        }

        private fun edge(color: Int, ground: Int) = color ushr 24 == 255 &&
            (sheet(color) || DocumentColors.inkCoverage(color, -1, ground) >= 0)

        private fun closedRim(pixels: IntArray, width: Int, height: Int, ground: Int, cancel: () -> Unit): Boolean {
            val r = ground ushr 16 and 255; val g = ground ushr 8 and 255; val b = ground and 255
            if (maxOf(r, g, b) - minOf(r, g, b) !in 1..6 || (54 * r + 183 * g + 19 * b) / 256 < 245) return false
            fun side(outer: Int, inner: Int, stride: Int, length: Int): Boolean {
                for (i in 0 until length) {
                    if (i % 64 == 0) cancel()
                    if (!edge(pixels[outer + i * stride], ground) ||
                        i > 0 && i < length - 1 && !sameTint(pixels[inner + i * stride], ground)) return false
                }
                return true
            }
            return side(0, width, 1, width) && side((height - 1) * width, (height - 2) * width, 1, width) &&
                side(0, 1, width, height) && side(width - 1, width - 2, width, height)
        }
    }
}
