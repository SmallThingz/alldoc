package app.smallthingz.alldoc.ui

import android.graphics.PointF
import app.smallthingz.alldoc.render.DocRenderCore
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Test

/** Decode renderer receipts through the selection implementation used by native pages. */
class NativeDecodedPageSelectionTest {
    @Test fun resolvedReceiptDirectionControlsNativeWordEndpointsAndCopy() {
        for ((word, rtl) in listOf("ABC" to true, "אבג" to false)) {
            val bytes = word.toByteArray(Charsets.UTF_8)
            val wire = ByteBuffer.allocate(32 + 28 + bytes.size).order(ByteOrder.LITTLE_ENDIAN).apply {
                put(byteArrayOf(90, 70, 84, 50))
                for (value in intArrayOf(1, 1, 2, 1, bytes.size, 1, 0)) putInt(value)
                putInt(0); putInt(word.length)
                for (value in floatArrayOf(.2f, .1f, .8f, .2f)) putFloat(value)
                putInt(if (rtl) 2 else 1)
                put(bytes)
            }.array()
            val source = DocRenderCore.decodeText(wire, 1, 2)
            val selected = requireNotNull(nativePageWordSelection(1, source, PointF(.5f, .15f)))
            assertEquals(word, selected.text)
            assertEquals(rtl, selected.startRtl)
            assertEquals(rtl, selected.endRtl)
            assertEquals(1, selected.page)
            assertEquals(if (rtl) .8f else .2f, selected.start.x, 0f)
            assertEquals(if (rtl) .2f else .8f, selected.end.x, 0f)
            assertEquals(0, selected.startOffset)
            assertEquals(word.length, selected.endOffset)
        }
    }

    @Test fun fineReceiptSelectAllPreservesCombiningAndSupplementaryScalars() {
        val value = "Ae\u0301😀 B"
        val bytes = value.toByteArray(Charsets.UTF_8)
        val ranges = listOf(0 to 1, 1 to 2, 2 to 3, 3 to 5, 5 to 6, 6 to 7)
        val wire = ByteBuffer.allocate(36 + 28 * (2 + ranges.size) + bytes.size)
            .order(ByteOrder.LITTLE_ENDIAN).apply {
                put(byteArrayOf(90, 70, 84, 51))
                for (number in intArrayOf(1, 0, 1, 1, bytes.size, 2, ranges.size, 0)) putInt(number)
                fun box(start: Int, end: Int, left: Float, right: Float) {
                    putInt(start); putInt(end)
                    for (number in floatArrayOf(left, .1f, right, .2f)) putFloat(number)
                    putInt(1)
                }
                box(0, 5, .1f, .5f); box(6, 7, .6f, .7f)
                for ((index, range) in ranges.withIndex()) box(range.first, range.second, .1f + index * .1f, .2f + index * .1f)
                put(bytes)
            }.array()
        val source = DocRenderCore.decodeText(wire, 0, 1)
        val selected = requireNotNull(nativePageAllSelection(0, source))
        assertEquals(value, selected.text)
        assertEquals(0, selected.startOffset)
        assertEquals(value.length, selected.endOffset)
        assertEquals(listOf("A", "e\u0301", "😀", " ", "B"),
            selected.boxes.map { source.text.substring(it.start, it.end) })
    }
}
