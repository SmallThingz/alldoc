package app.smallthingz.alldoc.engine

import java.io.ByteArrayInputStream
import java.io.File
import java.io.InterruptedIOException
import java.nio.file.Files
import java.text.Bidi
import org.junit.Assert.*
import org.junit.Test

class PlainTextBidiTest {
    private fun directory(block: (File) -> Unit) {
        val parent = File("build/tmp/plain-text-bidi-tests").toPath()
        Files.createDirectories(parent)
        val root = Files.createTempDirectory(parent, "directions-").toFile()
        try { block(root) } finally { root.deleteRecursively() }
    }
    private fun withText(text: String, block: (WindowedTextStore, PlainTextIndex, PlainTextBidi) -> Unit) = directory { root ->
        WindowedTextStore.create(ByteArrayInputStream(text.toByteArray()), root).use { store ->
            PlainTextIndex.create(store, root).use { pages ->
                PlainTextBidi.create(store, pages, root).use { directions -> block(store, pages, directions) }
            }
        }
        assertTrue(root.listFiles()!!.isEmpty())
    }
    /** Compare strong-source characters only: cross-cut weak/neutral/bracket resolution is not claimed. */
    private fun assertStrongDirections(text: String) = withText(text) { store, pages, directions ->
        val base = if (directions.directionAt(0)) Bidi.DIRECTION_RIGHT_TO_LEFT else Bidi.DIRECTION_LEFT_TO_RIGHT
        val reference = Bidi(text, base)
        assertTrue(pages.pageCount > 1)
        var covered = 0L
        repeat(pages.pageCount) { page ->
            val range = pages.pageRange(page)
            assertEquals(covered, range.start)
            val canonical = store.readRange(range.start, range.end)
            val prepared = directions.prepare(page, range.start, canonical)
            assertEquals(prepared.text.length + 1, prepared.sourceOffsets.size)
            assertEquals(0, prepared.sourceOffsets.first())
            assertEquals(canonical.length, prepared.sourceOffsets.last())
            assertTrue(prepared.sourceOffsets.toList().zipWithNext().all { (a, b) -> a <= b })
            assertTrue(prepared.text.length <= 3 * canonical.length + 128 + 33)
            val native = Bidi(prepared.text, base)
            for (at in prepared.text.indices) {
                val source = prepared.sourceOffsets[at]
                if (prepared.sourceOffsets[at + 1] == source || !prepared.text[at].isLetter()) continue
                val global = range.start.toInt() + source
                assertEquals("page=$page source=$global", reference.getLevelAt(global) and 1, native.getLevelAt(at) and 1)
            }
            covered = range.end
        }
        assertEquals(text.length.toLong(), covered)
    }

    @Test fun overridesEmbeddingsAndNestedIsolatesCarryAcrossPages() {
        for (body in listOf(
            "\u202e" + "ABC ".repeat(2000) + "\u202c tail",
            "\u202d" + "אבג ".repeat(2000) + "\u202c tail",
            "\u2067\u202e" + "ABC ".repeat(1200) + "\u2069 END",
            "\u202e\u2066" + "אבג ".repeat(1200) + "\u2069 ABC\u202c",
            "\u2068\u2066אבג\u2069" + "ABC ".repeat(1200) + "\u2069 tail",
        )) assertStrongDirections(body)
    }

    @Test fun overflowCountersAboveAndAtPageCapacityDoNotDrainEarly() {
        for (count in listOf(2048, 2049, 9000)) {
            assertStrongDirections("\u202a".repeat(63 + count) + "\u202c".repeat(count) + "אבג ".repeat(900) + "\u202c".repeat(63))
            assertStrongDirections("\u2066".repeat(63 + count) + "\u2069".repeat(count) + "אבג ".repeat(900) + "\u2069".repeat(63))
        }
        // An outer valid PDI clears embeddings nested inside that isolate after overflow drains.
        assertStrongDirections("\u2067" + "\u202a".repeat(9000) + "\u2066".repeat(9000) +
            "\u2069".repeat(9000) + "\u2069" + "אבג ABC ".repeat(500))
    }

    @Test fun paragraphBaseAndFsiLookAheadIgnoreNestedIsolateText() {
        val text = "\u2068" + " ".repeat(2300) + "\u2067אבג\u2069" + " ".repeat(2300) + "ABC\u2069"
        withText(text) { store, pages, directions ->
            assertFalse(directions.directionAt(0))
            val range = pages.pageRange(0)
            val prepared = directions.prepare(0, range.start, store.readRange(range.start, range.end))
            assertEquals('\u200e', prepared.text.first())
            assertEquals("FSI chooses the later L outside nested isolates", '\u2066', prepared.text[1])
        }
        withText("אבג " + "ABC ".repeat(1200)) { _, _, directions ->
            assertTrue(directions.directionAt(0))
            assertTrue("Continuation retains original paragraph base", directions.directionAt(3000))
        }
        withText("\u2067אבג\u2069 ABC") { _, _, directions ->
            assertFalse("P2 skips isolate content", directions.directionAt(0))
        }
    }

    @Test fun separatorsResetParagraphsWithoutChangingCanonicalUnicodeCoordinates() {
        val text = "\u202eABC\u2028DEF\r\nאבג\rABC\u2029אבג🙂e\u0301"
        withText(text) { store, pages, directions ->
            assertFalse(directions.directionAt(text.indexOf("DEF").toLong()))
            assertTrue(directions.directionAt(text.indexOf("אבג").toLong()))
            val canonical = store.readRange(0, store.length)
            val prepared = directions.prepare(0, 0, canonical)
            assertTrue(prepared.text.contains('\u2028'))
            assertFalse(prepared.text.contains('\r'))
            assertFalse(prepared.text.contains('\u2029'))
            assertEquals(3, prepared.text.count { it == '\n' })
            assertEquals(4, prepared.text.count { it == '\u200e' || it == '\u200f' })
            val restored = buildString {
                for (at in prepared.text.indices) {
                    val start = prepared.sourceOffsets[at]
                    val end = prepared.sourceOffsets[at + 1]
                    append(canonical, start, end)
                }
            }
            assertEquals(text, restored)
            assertEquals(1, pages.pageCount)
        }
    }

    @Test fun supplementaryFirstStrongAndGraphemeSafePagesKeepExactMappings() {
        // U+1E900 ADLAM CAPITAL ALIF is an R strong scalar; its surrogate pair may not be split.
        val text = "𞤀 " + "🙂e\u0301 ".repeat(1800)
        withText(text) { store, pages, directions ->
            assertTrue(directions.directionAt(0))
            repeat(pages.pageCount) { page ->
                val range = pages.pageRange(page)
                val canonical = store.readRange(range.start, range.end)
                val prepared = directions.prepare(page, range.start, canonical)
                assertEquals(canonical, prepared.text.substring(prepared.sourceOffsets.indexOfFirst { it == 1 } - 1))
                assertFalse(canonical.first().isLowSurrogate())
                assertFalse(canonical.last().isHighSurrogate())
            }
        }
    }

    @Test fun emptyClosedAndSecondPassCancellationRemainTruthful() = directory { root ->
        WindowedTextStore.create(ByteArrayInputStream(byteArrayOf()), root).use { store ->
            PlainTextIndex.create(store, root).use { pages ->
                val directions = PlainTextBidi.create(store, pages, root)
                val prepared = directions.prepare(0, 0, "")
                assertEquals(0, prepared.sourceOffsets.last())
                assertFalse(directions.directionAt(0))
                directions.close(); directions.close()
                try { directions.prepare(0, 0, ""); fail("Closed metadata must not shape text") }
                catch (_: java.io.IOException) { }
            }
        }
        val text = "\u202eABC ".repeat(2000)
        WindowedTextStore.create(ByteArrayInputStream(text.toByteArray()), root).use { store ->
            PlainTextIndex.create(store, root).use { pages ->
                val before = root.listFiles()!!.toSet()
                var secondPass = false
                try {
                    PlainTextBidi.create(store, pages, root) {
                        if (root.listFiles()!!.any { it.name.startsWith("alldoc-text-bidi-pages-") && it.length() > 0L }) {
                            secondPass = true
                            throw InterruptedIOException("cancel second pass")
                        }
                    }
                    fail("Cancellation must interrupt checkpoint construction")
                } catch (_: InterruptedIOException) { }
                assertTrue(secondPass)
                assertEquals(before, root.listFiles()!!.toSet())
                assertEquals("\u202eABC", store.readRange(0, 4))
            }
        }
    }

    @Test fun finalizedParagraphRecordsPreserveExactBoundaryAndIsolateMetadata() = directory { root ->
        val unresolved = "\u2068 12\u2069ב"
        val nested = "\u2068\u2067ב\u2069A\u2069ב"
        // Independent expected (UTF-16 start, first-strong direction, explicit-control flag).
        // Preserve unresolved -1 in storage; consumers apply default LTR later.
        val cases = listOf(
            "" to listOf(Triple(0L, -1, 0)),
            "A\n" to listOf(Triple(0L, 0, 0), Triple(2L, -1, 0)),
            "A\r\nב" to listOf(Triple(0L, 0, 0), Triple(2L, -1, 0), Triple(3L, 1, 0)),
            "A\u2028ב\u2029" to listOf(Triple(0L, 0, 0), Triple(4L, -1, 0)),
            "A\u2067ב\nג\u2069" to listOf(Triple(0L, 0, 1), Triple(4L, 1, 1)),
            unresolved to listOf(Triple(0L, 1, 1)),
            nested to listOf(Triple(0L, 1, 1)),
            "\u2069A" to listOf(Triple(0L, 0, 1)),
            " \u202c" to listOf(Triple(0L, -1, 1)),
            "123" to listOf(Triple(0L, -1, 0)),
        )
        for ((text, expected) in cases) {
            WindowedTextStore.create(ByteArrayInputStream(text.toByteArray()), root).use { store ->
                PlainTextIndex.create(store, root).use { pages ->
                    PlainTextBidi.create(store, pages, root).use {
                        val bytes = java.io.ByteArrayOutputStream()
                        java.io.DataOutputStream(bytes).use { output ->
                            for ((start, direction, explicit) in expected) {
                                output.writeLong(start); output.writeInt(direction); output.writeInt(explicit)
                            }
                        }
                        val paragraphs = root.listFiles()!!.single { file -> file.name.startsWith("alldoc-text-bidi-paragraphs-") }
                        assertArrayEquals("Exact finalized paragraph records", bytes.toByteArray(), paragraphs.readBytes())
                        val expectedIsolates = when (text) {
                            unresolved -> arrayOf(longArrayOf(0L, -1L, 0L, -1L))
                            nested -> arrayOf(longArrayOf(0L, 0L, 0L, -1L), longArrayOf(1L, 1L, 0L, 0L))
                            else -> null
                        }
                        if (expectedIsolates != null) {
                            val isolateBytes = java.io.ByteArrayOutputStream()
                            java.io.DataOutputStream(isolateBytes).use { output ->
                                for (record in expectedIsolates) {
                                    output.writeLong(record[0]); output.writeInt(record[1].toInt())
                                    output.writeInt(record[2].toInt()); output.writeLong(record[3])
                                }
                            }
                            val isolates = root.listFiles()!!.single { file -> file.name.startsWith("alldoc-text-bidi-isolates-") }
                            assertArrayEquals("Nested and unresolved isolate records stay exact", isolateBytes.toByteArray(), isolates.readBytes())
                        }
                        assertEquals(text, store.readRange(0, store.length))
                    }
                }
            }
            assertTrue(root.listFiles()!!.isEmpty())
        }
    }

    @Test fun sequentialParagraphBuffersKeepDirectionsAndExactSourceAcrossBoundaries() {
        val starts = ArrayList<Pair<Int, Boolean>>()
        val text = buildString {
            repeat(1100) { row ->
                starts += length to (row % 4 == 0)
                append(when (row % 4) {
                    0 -> "אבג $row\n"
                    1 -> "Latin $row\n"
                    2 -> "\u2067אבג\u2069 123 $row\n"
                    else -> "\u2068אבג\u2069 Latin $row\n"
                })
            }
        }
        withText(text) { store, pages, directions ->
            // 1,101 finalized records cross both 512-record boundaries of the bounded 8 KiB writer.
            for ((offset, rtl) in starts) assertEquals("Paragraph at $offset", rtl, directions.directionAt(offset.toLong()))
            assertFalse("The trailing empty paragraph has default LTR direction", directions.directionAt(store.length))
            val restored = buildString {
                repeat(pages.pageCount) { page ->
                    val range = pages.pageRange(page)
                    val canonical = store.readRange(range.start, range.end)
                    val prepared = directions.prepare(page, range.start, canonical)
                    assertEquals(prepared.text.length + 1, prepared.sourceOffsets.size)
                    assertEquals(0, prepared.sourceOffsets.first())
                    assertEquals(canonical.length, prepared.sourceOffsets.last())
                    assertTrue(prepared.sourceOffsets.asList().zipWithNext().all { (a, b) -> a <= b })
                    for (at in prepared.text.indices)
                        append(canonical, prepared.sourceOffsets[at], prepared.sourceOffsets[at + 1])
                }
            }
            assertEquals(text, restored)
        }
    }

    @Test fun sequentialParagraphReadFailuresRemoveOnlyOwnedPartialMetadata() = directory { root ->
        for (kind in listOf("truncate", "offset", "direction", "context")) {
            val text = "row\n".repeat(if (kind == "truncate") 40 else 700)
            WindowedTextStore.create(ByteArrayInputStream(text.toByteArray()), root).use { store ->
                PlainTextIndex.create(store, root).use { pages ->
                    val before = root.listFiles()!!.toSet()
                    val first = pages.pageRange(0)
                    var changed = false
                    try {
                        PlainTextBidi.create(store, pages, root) {
                            if (!changed && root.listFiles()!!.any {
                                it.name.startsWith("alldoc-text-bidi-pages-") && it.length() > 0L
                            }) {
                                changed = true
                                val paragraphs = root.listFiles()!!.single { it.name.startsWith("alldoc-text-bidi-paragraphs-") }
                                java.io.RandomAccessFile(paragraphs, "rw").use { file ->
                                    if (kind == "truncate") {
                                        // Truncating the completed table during reading must reject success.
                                        file.setLength(0)
                                    } else {
                                        // Corrupt a later record. Existing offset/direction/context checks must survive.
                                        file.seek(600L * 16L + when (kind) { "direction" -> 8L; "context" -> 12L; else -> 0L })
                                        if (kind == "offset") file.writeLong(-1L) else file.writeInt(7)
                                    }
                                }
                            }
                        }.use { fail("$kind must fail instead of publishing invalid direction metadata") }
                    } catch (failure: java.io.IOException) {
                        if (kind != "truncate") assertEquals(when (kind) {
                            "offset" -> "Text paragraph record is missing."
                            "direction" -> "Text paragraph direction is invalid."
                            else -> "Text paragraph context is invalid."
                        }, failure.message)
                    }
                    assertTrue("The mutation occurred after checkpoint construction began", changed)
                    assertEquals(before, root.listFiles()!!.toSet())
                    assertEquals(first, pages.pageRange(0))
                    assertEquals(text, store.readRange(0, store.length))
                }
            }
            assertTrue(root.listFiles()!!.isEmpty())
        }
    }

    @Test fun cancellationDeletesOnlyPartialOwnedMetadataAndRetainsUsableSource() = directory { root ->
        val text = "\u2068abc\u2069\n".repeat(5000)
        WindowedTextStore.create(ByteArrayInputStream(text.toByteArray()), root).use { store ->
            PlainTextIndex.create(store, root).use { pages ->
                val before = root.listFiles()!!.toSet()
                var checks = 0
                try {
                    PlainTextBidi.create(store, pages, root) { if (++checks > 12) throw InterruptedIOException("cancel") }
                    fail("Cancellation must interrupt metadata creation")
                } catch (_: InterruptedIOException) { }
                assertEquals(before, root.listFiles()!!.toSet())
                PlainTextBidi.create(store, pages, root).use { directions ->
                    try {
                        directions.prepare(0, 0, store.readRange(0, pages.pageRange(0).end)) { throw InterruptedIOException("cancel") }
                        fail("Cancelled layout preparation")
                    } catch (_: InterruptedIOException) { }
                    assertFalse(directions.directionAt(0))
                }
                assertEquals(before, root.listFiles()!!.toSet())
                assertEquals(text.substring(0, 10), store.readRange(0, 10))
            }
        }
    }
}
