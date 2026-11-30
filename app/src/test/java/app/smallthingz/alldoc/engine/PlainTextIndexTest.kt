package app.smallthingz.alldoc.engine

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class PlainTextIndexTest {
    private fun directory(block: (File) -> Unit) {
        val parent = File("build/tmp/plain-text-index-tests").toPath()
        Files.createDirectories(parent)
        val root = Files.createTempDirectory(parent, "alldoc-index-test-").toFile()
        try { block(root) } finally { root.deleteRecursively() }
    }
    private fun store(root: File, text: String) = WindowedTextStore.create(ByteArrayInputStream(text.toByteArray()), root)

    @Test fun pagesCoverTailBeyondOldPrefixExactlyOnceAndMapOffsets() = directory { root ->
        val text = ("Line 🙂 e\u0301 中文\r\n".repeat(80_000)) + "unique-tail"
        store(root, text).use { document ->
            PlainTextIndex.create(document, root).use { index ->
                var next = 0L
                var total = 0L
                for (page in 0 until index.pageCount) {
                    val range = index.pageRange(page)
                    assertEquals(next, range.start)
                    assertTrue(range.end > range.start)
                    val value = document.readRange(range.start, range.end)
                    assertEquals(text.substring(range.start.toInt(), range.end.toInt()), value)
                    assertEquals(page, index.pageAt(range.start))
                    assertEquals(page, index.pageAt(range.end - 1L))
                    assertTrue(value.length <= PlainTextIndex.PAGE_CHARS + 1)
                    next = range.end
                    total += value.length
                }
                assertEquals(text.length.toLong(), next)
                assertEquals(document.length, total)
                assertEquals(index.pageCount - 1, index.pageAt(document.length))
                val tail = document.search("unique-tail", true, false, 0, true).selected!!
                val page = index.pageAt(tail.start)
                val range = index.pageRange(page)
                assertTrue(tail.start in range.start until range.end)
                assertEquals("unique-tail", document.readRange(tail.start, tail.end))
            }
            assertEquals(1, root.listFiles()!!.size)
        }
        assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun nearbyWholeSourceLineWinsOverAnOrphanedWordPrefix() = directory { root ->
        val line = "10996 A measured interface ".padEnd(118, 'x') + "\n"
        val text = line.repeat(40) + "complete tail"
        store(root, text).use { document ->
            PlainTextIndex.create(document, root).use { index ->
                val first = index.pageRange(0)
                assertEquals("Keep the next source line together, including its short prefix", (line.length * 17).toLong(), first.end)
                assertEquals(line.repeat(17), document.readRange(first.start, first.end))
                assertTrue(index.pageRange(1).let { document.readRange(it.start, it.end) }.startsWith("10996 A measured"))
                val restored = buildString {
                    repeat(index.pageCount) { page ->
                        val range = index.pageRange(page)
                        append(document.readRange(range.start, range.end))
                    }
                }
                assertEquals(text, restored)
            }
        }
    }

    @Test fun longSourceLineUsesNearbyWhitespaceWithoutSplittingOrdinaryWords() = directory { root ->
        val text = "measured ".repeat(700) + "tail"
        store(root, text).use { document ->
            PlainTextIndex.create(document, root).use { index ->
                assertEquals(2043L, index.pageRange(0).end)
                var next = 0L
                for (page in 0 until index.pageCount) {
                    val range = index.pageRange(page)
                    assertEquals(next, range.start)
                    assertTrue(range.end - range.start <= PlainTextIndex.PAGE_CHARS)
                    if (range.end < document.length) {
                        assertEquals(' ', text[range.end.toInt() - 1])
                        assertTrue(text.substring(range.end.toInt()).startsWith("measured "))
                    }
                    next = range.end
                }
                assertEquals(text.length.toLong(), next)
            }
        }
    }

    @Test fun longTokenFallbackPreservesExactCrossPageSearchOffsets() = directory { root ->
        val marker = "CrossPageNeedle"
        val text = "x".repeat(2046) + marker + "z".repeat(2300)
        store(root, text).use { document ->
            PlainTextIndex.create(document, root).use { pages ->
                assertEquals(2048L, pages.pageRange(0).end)
                TextSearchIndex.create(document, marker, root).use { search ->
                    assertEquals(1L, search.totalCount)
                    val hit = search.matchAt(0)
                    assertEquals(WindowedTextStore.Match(2046L, 2046L + marker.length), hit)
                    assertEquals(0, pages.pageAt(hit.start))
                    assertEquals(1, pages.pageAt(hit.end - 1))
                    assertEquals(marker, document.readRange(hit.start, hit.end))
                }
            }
        }
        // A distant space or non-breaking space must not create a tiny page or defeat the bound.
        for (text in listOf("a " + "z".repeat(4000), "z".repeat(2010) + "\u00a0" + "z".repeat(1000))) {
            store(root, text).use { document ->
                PlainTextIndex.create(document, root).use { pages ->
                    assertEquals(2048L, pages.pageRange(0).end)
                }
            }
        }
    }

    @Test fun scalarCrLfAndExtendedGraphemeBoundariesStayAtomic() = directory { root ->
        for (atomic in listOf("🙂", "\r\n", "e\u0301", "👩‍👩‍👧‍👦", "🇨🇦")) {
            val text = "a".repeat(PlainTextIndex.PAGE_CHARS - 1) + atomic + "z".repeat(4000)
            store(root, text).use { document ->
                PlainTextIndex.create(document, root).use { index ->
                    val expectedBoundaries = TextGraphemes(text).boundaries.toSet()
                    var next = 0L
                    for (page in 0 until index.pageCount) {
                        val range = index.pageRange(page)
                        assertEquals(next, range.start)
                        assertTrue(range.start.toInt() in expectedBoundaries)
                        assertTrue(range.end.toInt() in expectedBoundaries)
                        next = range.end
                    }
                    assertEquals(text.length.toLong(), next)
                }
            }
        }
    }

    @Test fun allHardLineSeparatorsUseTheSameThirtyTwoBreakPageBudget() = directory { root ->
        for (separator in listOf("\n", "\r", "\r\n", "\u2028", "\u2029")) {
            val line = "row$separator"
            val text = line.repeat(65)
            store(root, text).use { document ->
                PlainTextIndex.create(document, root).use { index ->
                    assertEquals(separator, 3, index.pageCount)
                    assertEquals(line.repeat(32), document.readRange(0, index.pageRange(0).end))
                    assertEquals(line.repeat(32), index.pageRange(1).let { document.readRange(it.start, it.end) })
                    assertEquals(line, index.pageRange(2).let { document.readRange(it.start, it.end) })
                }
            }
        }
    }

    @Test fun exactMaximumAtomicGraphemeIsAcceptedButLargerOneFailsWithoutPrefixSuccess() = directory { root ->
        val atomic = "a" + "\u0301".repeat(PlainTextIndex.MAX_GRAPHEME_CHARS - 1)
        store(root, atomic + "🙂tail").use { document ->
            PlainTextIndex.create(document, root).use { index ->
                assertEquals(PlainTextIndex.MAX_GRAPHEME_CHARS.toLong(), index.pageRange(0).end)
                assertEquals(2, index.pageCount)
                assertEquals("🙂tail", index.pageRange(1).let { document.readRange(it.start, it.end) })
            }
        }
        store(root, "prefix\n" + atomic + "\u0301tail").use { document ->
            try { PlainTextIndex.create(document, root); fail("Oversized atomic grapheme must fail explicitly") }
            catch (failure: IOException) { assertTrue(failure.message!!.contains("grapheme")) }
            assertEquals("Only the source spool may remain after failed indexing", 1, root.listFiles()!!.size)
            assertEquals("prefix", document.readRange(0, 6))
        }
    }

    @Test fun cancelledCreationDeletesOnlyItsOwnPartialIndexAndSourceRemainsReadable() = directory { root ->
        store(root, "page text\n".repeat(25_000)).use { document ->
            val source = root.listFiles()!!.single()
            var checks = 0
            try {
                PlainTextIndex.create(document, root, check = {
                    if (++checks > 20) throw InterruptedIOException("cancelled")
                })
                fail("Indexing must observe cancellation")
            } catch (_: InterruptedIOException) { }
            assertEquals(listOf(source), root.listFiles()!!.toList())
            assertEquals("page", document.readRange(0, 4))
            PlainTextIndex.create(document, root).use { index -> assertTrue(index.pageCount > 1) }
        }
    }

    @Test fun emptyClosedAndOutOfRangeIndicesAreTruthful() = directory { root ->
        store(root, "").use { document ->
            val index = PlainTextIndex.create(document, root)
            assertEquals(1, index.pageCount)
            assertEquals(0L, index.length)
            assertEquals(PlainTextIndex.Range(0, 0), index.pageRange(0))
            assertEquals(0, index.pageAt(0))
            try { index.pageRange(1); fail("Page outside index") } catch (_: IllegalArgumentException) { }
            try { index.pageAt(1); fail("Offset outside source") } catch (_: IllegalArgumentException) { }
            index.close()
            index.close()
            try { index.pageRange(0); fail("Closed index") } catch (_: IOException) { }
            try { index.pageAt(0); fail("Closed index") } catch (_: IOException) { }
        }
        assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun cancelledReadDoesNotInvalidateCompletedIndexAndCorruptedLengthFails() = directory { root ->
        store(root, "line\n".repeat(10_000)).use { document ->
            PlainTextIndex.create(document, root).use { index ->
                try { index.pageAt(document.length / 2) { throw InterruptedIOException("cancelled") }; fail("Cancelled lookup") }
                catch (_: InterruptedIOException) { }
                assertEquals(0, index.pageAt(0))
                val file = root.listFiles()!!.single { it.extension == "index" }
                file.appendBytes(byteArrayOf(1))
                try { index.pageRange(0); fail("Corrupted index size") } catch (_: IOException) { }
            }
        }
    }
}
