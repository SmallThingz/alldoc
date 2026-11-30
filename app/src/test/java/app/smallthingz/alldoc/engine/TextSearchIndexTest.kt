package app.smallthingz.alldoc.engine

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class TextSearchIndexTest {
    private fun directory(block: (File) -> Unit) {
        val parent = File("build/tmp/text-search-index-tests").toPath()
        Files.createDirectories(parent)
        val root = Files.createTempDirectory(parent, "alldoc-search-test-").toFile()
        try { block(root) } finally { root.deleteRecursively() }
    }

    private fun store(root: File, value: String): WindowedTextStore =
        WindowedTextStore.create(ByteArrayInputStream(value.toByteArray(StandardCharsets.UTF_8)), root)

    private fun indexFiles(root: File): List<File> = root.listFiles()!!.filter { it.name.startsWith("alldoc-text-search-") }

    @Test fun findsLateAndWindowBoundaryMatchesInTheCompleteSnapshot() = directory { root ->
        val first = WindowedTextStore.WINDOW_CHARS - 2
        val text = "x".repeat(first) + "Needle" + "y".repeat(1_300_000) + "nEEdLE"
        store(root, text).use { document ->
            TextSearchIndex.create(document, "needle", root).use { index ->
                assertEquals(2L, index.totalCount)
                assertEquals(WindowedTextStore.Match(first.toLong(), first + 6L), index.matchAt(0))
                val last = text.length - 6L
                assertEquals(WindowedTextStore.Match(last, last + 6L), index.matchAt(1))
                assertEquals(index.matchAt(0), index.matchAt((1L + 1L) % index.totalCount))
                assertEquals(index.matchAt(1), index.matchAt((0L + index.totalCount - 1L) % index.totalCount))
            }
            assertTrue(document.readWindow(0).text.startsWith("x"))
            assertTrue(indexFiles(root).isEmpty())
        }
        assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun queryEquivalenceKeepsExactCaseFoldOffsetsWithoutUnicodeExpansion() = directory { root ->
        val text = "iKsß|İKſẞ|ıkSß|ss"
        store(root, text).use { document ->
            TextSearchIndex.create(document, "iKsß", root).use { index ->
                assertEquals(3L, index.totalCount)
                for (query in listOf("iKsß", "İKſẞ", "ıkSß")) {
                    assertTrue(index.matchesQuery(query))
                    for (ordinal in 0L..2L) {
                        assertEquals(WindowedTextStore.Match(ordinal * 5L, ordinal * 5L + 4L), index.matchAt(ordinal))
                    }
                }
                for (query in listOf("iKss", "iKSSS", "iKxß", "", "ss")) assertFalse(index.matchesQuery(query))
            }
            TextSearchIndex.create(document, "ss", root).use { different ->
                assertEquals("Sharp S must not expand into two source units", 1L, different.totalCount)
                assertEquals(WindowedTextStore.Match(15L, 17L), different.matchAt(0))
                assertFalse(different.matchesQuery("ß"))
            }
        }
    }

    @Test fun sparseCheckpointsPreserveAllMatchOrdinalsAndKeepOnlyOneIn256() = directory { root ->
        val text = "Aa-".repeat(2_001)
        store(root, text).use { document ->
            TextSearchIndex.create(document, "aA", root).use { index ->
                assertEquals(2_001L, index.totalCount)
                assertEquals(8L * 2L * java.lang.Long.BYTES, indexFiles(root).single().length())
                for (ordinal in listOf(0L, 1L, 254L, 255L, 256L, 257L, 511L, 512L, 1_999L, 2_000L)) {
                    assertEquals(WindowedTextStore.Match(ordinal * 3L, ordinal * 3L + 2L), index.matchAt(ordinal))
                }
            }
        }
    }

    @Test fun navigationBeginsAtItsSparseCheckpointInsteadOfRecountingThePrefix() = directory { root ->
        // A long unmatched prefix makes a whole-file rescan observable through cancellation checks.
        val prefix = "z".repeat(1_300_000)
        val text = prefix + "needle ".repeat(513)
        store(root, text).use { document ->
            TextSearchIndex.create(document, "needle", root).use { index ->
                var checks = 0
                val match = index.matchAt(512) {
                    if (++checks > 32) throw InterruptedIOException("Unexpected whole-file navigation scan")
                }
                val expected = prefix.length + 512L * 7L
                assertEquals(WindowedTextStore.Match(expected, expected + 6L), match)
            }
        }
    }

    @Test fun distanceCheckpointsAvoidRescanningLongGapsForTheNextOrdinal() = directory { root ->
        val gap = "z".repeat(1_300_000)
        val text = "needle" + gap + "NEEDLE" + gap + "needle"
        store(root, text).use { document ->
            TextSearchIndex.create(document, "needle", root).use { index ->
                assertEquals(3L, index.totalCount)
                assertEquals(3L * 2L * java.lang.Long.BYTES, indexFiles(root).single().length())
                for (ordinal in listOf(1L, 2L, 0L)) {
                    var checks = 0
                    val match = index.matchAt(ordinal) {
                        if (++checks > 32) throw InterruptedIOException("Unexpected unmatched-gap navigation scan")
                    }
                    val start = ordinal * (gap.length + 6L)
                    assertEquals(WindowedTextStore.Match(start, start + 6L), match)
                }
            }
        }
    }

    @Test fun caseInsensitiveLiteralSearchIsNonOverlappingAndPreservesSupplementaryText() = directory { root ->
        store(root, "aaaaA|CATcatCaT|🙂CaT🙂").use { document ->
            TextSearchIndex.create(document, "aa", root).use { index ->
                assertEquals(2L, index.totalCount)
                assertEquals(WindowedTextStore.Match(0, 2), index.matchAt(0))
                assertEquals(WindowedTextStore.Match(2, 4), index.matchAt(1))
            }
            TextSearchIndex.create(document, "cat", root).use { index ->
                assertEquals(4L, index.totalCount)
                assertEquals(WindowedTextStore.Match(6, 9), index.matchAt(0))
                assertEquals(WindowedTextStore.Match(18, 21), index.matchAt(3))
            }
            TextSearchIndex.create(document, "🙂cat🙂", root).use { index ->
                assertEquals(1L, index.totalCount)
                assertEquals(WindowedTextStore.Match(16, 23), index.matchAt(0))
            }
        }
    }

    @Test fun createCancellationDeletesOnlyItsPartialIndexAndLeavesTheStoreUsable() = directory { root ->
        store(root, "needle ".repeat(100_000)).use { document ->
            var checks = 0
            try {
                TextSearchIndex.create(document, "needle", root) {
                    if (++checks > 8) throw InterruptedIOException("Cancelled creation")
                }
                fail("Index creation must observe cancellation")
            } catch (_: InterruptedIOException) { }
            assertTrue(indexFiles(root).isEmpty())
            assertTrue(document.readWindow(0).text.startsWith("needle"))
            TextSearchIndex.create(document, "needle", root).use { recovered ->
                assertEquals(100_000L, recovered.totalCount)
                assertEquals(WindowedTextStore.Match(99_999L * 7L, 99_999L * 7L + 6L), recovered.matchAt(99_999))
            }
        }
    }

    @Test fun navigationCancellationRetainsTheCompletedIndex() = directory { root ->
        val unit = "needle" + "-".repeat(1_024)
        store(root, unit.repeat(300)).use { document ->
            TextSearchIndex.create(document, "needle", root).use { index ->
                val file = indexFiles(root).single()
                val before = file.readBytes()
                var checks = 0
                try {
                    index.matchAt(255) { if (++checks > 20) throw InterruptedIOException("Cancelled navigation") }
                    fail("Navigation must observe cancellation")
                } catch (_: InterruptedIOException) { }
                assertArrayEquals(before, file.readBytes())
                val expected = 255L * unit.length
                assertEquals(WindowedTextStore.Match(expected, expected + 6L), index.matchAt(255))
                assertEquals(300L, index.totalCount)
            }
        }
    }

    @Test fun emptyAbsentAndInvalidOrdinalsDoNotInventMatches() = directory { root ->
        for (text in listOf("", "readable text")) store(root, text).use { document ->
            for (query in listOf("", "missing")) TextSearchIndex.create(document, query, root).use { index ->
                assertEquals(0L, index.totalCount)
                assertEquals(0L, indexFiles(root).single().length())
                try { index.matchAt(0); fail("No match may be returned for an empty result") }
                catch (_: IllegalArgumentException) { }
            }
            try { TextSearchIndex.create(document, "q".repeat(257), root); fail("Oversized query must fail") }
            catch (_: IllegalArgumentException) { }
            assertTrue(indexFiles(root).isEmpty())
        }
        store(root, "one one").use { document ->
            TextSearchIndex.create(document, "one", root).use { index ->
                for (ordinal in listOf(-1L, 2L, Long.MAX_VALUE)) {
                    try { index.matchAt(ordinal); fail("Invalid ordinal must fail") }
                    catch (_: IllegalArgumentException) { }
                }
            }
        }
    }

    @Test fun closedOrDamagedIndexesFailAndCleanupCanBeRetried() = directory { root ->
        store(root, "one one").use { document ->
            val index = TextSearchIndex.create(document, "one", root)
            val file = indexFiles(root).single()
            file.writeBytes(byteArrayOf(0))
            try { index.matchAt(0); fail("Truncated checkpoint file must fail") } catch (_: IOException) { }
            assertTrue(file.delete())
            assertTrue(file.mkdir())
            val blocker = File(file, "owned-test-blocker").apply { writeText("owned") }
            try { index.close(); fail("Failed deletion must be reported") } catch (_: IOException) { }
            try { index.matchAt(0); fail("Retired index must reject navigation") } catch (_: IOException) { }
            assertTrue(blocker.delete())
            index.close()
            index.close()
            assertTrue(indexFiles(root).isEmpty())
            assertEquals("one one", document.readWindow(0).text)
        }
    }

    @Test fun indexingAndNavigationNeverChangeTheOriginalFile() = directory { root ->
        val original = File(root, "source.txt")
        original.writeText("begin\r\n" + "🙂 line\n".repeat(70_000) + "last needle")
        fun digest() = MessageDigest.getInstance("SHA-256").digest(original.readBytes())
        val before = digest()
        WindowedTextStore.create(original.inputStream(), root).use { document ->
            TextSearchIndex.create(document, "NEEDLE", root).use { index ->
                assertEquals(1L, index.totalCount)
                assertEquals(document.length, index.matchAt(0).end)
                assertArrayEquals(before, digest())
            }
        }
        assertArrayEquals(before, digest())
        assertEquals(listOf(original), root.listFiles()!!.toList())
    }
}
