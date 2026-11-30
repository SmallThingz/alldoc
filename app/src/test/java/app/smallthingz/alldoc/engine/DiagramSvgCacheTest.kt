package app.smallthingz.alldoc.engine

import org.junit.Assert.*
import org.junit.Test

class DiagramSvgCacheTest {
    private val renderer = Any()
    private val backend = DiagramBackendIdentity("native-mermaid", "0.10.0-alpha.2", outputPolicyVersion = 1, semanticVersion = 1)

    @Test fun twoCompletedLayoutsCanUseEitherSupportedEngine() {
        for ((firstEngine, secondEngine) in listOf("dot" to "mermaid", "mermaid" to "mermaid", "dot" to "dot")) {
            val cache = DiagramSvgCache<String>(1024)
            val first = key("first source", firstEngine)
            val second = key("second source", secondEngine)
            val firstValue = value("first-layout", producer = 11)
            val secondValue = value("second-layout", producer = 12)
            assertNull(cache.lookup(cache.probe(first)))
            cache.publish(cache.probe(first), firstValue, cancelled = false)
            cache.publish(cache.probe(second), secondValue, cancelled = false)
            assertSame(firstValue, cache.lookup(cache.probe(first)))
            assertSame(secondValue, cache.lookup(cache.probe(second)))
            assertEquals(11, cache.lookup(cache.probe(first))!!.producerJobId!!)
            assertEquals(12, cache.lookup(cache.probe(second))!!.producerJobId!!)
        }
    }

    @Test fun lookupRequiresExactSourceConfigurationRendererAndEngine() {
        val cache = DiagramSvgCache<String>(1024)
        val original = key("Aa", "dot")
        val payload = value("layout")
        cache.publish(cache.probe(original), payload, cancelled = false)
        assertEquals("Aa".hashCode(), "BB".hashCode())
        assertSame(payload, cache.lookup(cache.probe(original.copy(source = String(charArrayOf('A', 'a'))))))
        for (different in listOf(
            original.copy(source = "BB"),
            original.copy(source = "Aa\n"),
            original.copy(configuration = "large-font"),
            original.copy(renderer = Any()),
            original.copy(engine = "mermaid"),
            original.copy(engine = "DOT"),
        )) assertNull("Different complete key must miss: $different", cache.lookup(cache.probe(different)))
        assertSame(payload, cache.lookup(cache.probe(original)))

        val backendKey = original.copy(engine = "mermaid", renderer = backend)
        val backendValue = value("backend-layout")
        cache.publish(cache.probe(backendKey), backendValue, cancelled = false)
        val equalBackend = backend.copy()
        assertNotSame(backend, equalBackend)
        assertSame(backendValue, cache.lookup(cache.probe(backendKey.copy(renderer = equalBackend))))
        for (different in listOf(
            backend.copy(id = "other-mermaid"),
            backend.copy(version = "0.10.0-alpha.3"),
            backend.copy(outputPolicyVersion = 2),
            backend.copy(semanticVersion = 2),
        )) assertNull("Changed backend contract must miss: $different",
            cache.lookup(cache.probe(backendKey.copy(renderer = different))))
        assertSame(backendValue, cache.lookup(cache.probe(backendKey)))
        assertSame(payload, cache.lookup(cache.probe(original)))
    }

    @Test fun clearRejectsInFlightResultsEvenWhenConfigurationReturnsToA() {
        val cache = DiagramSvgCache<String>(1024)
        val a = key("source", "dot", configuration = "A")
        val b = a.copy(configuration = "B")
        val oldA = cache.probe(a)
        cache.publish(oldA, value("old-A"), cancelled = false)
        cache.clear() // Application configuration or memory callback: A -> B.
        val oldB = cache.probe(b)
        cache.publish(oldB, value("old-B"), cancelled = false)
        cache.clear() // B -> A must not revive the original A token.
        val freshA = cache.probe(a)
        val fresh = value("fresh-A")
        cache.publish(freshA, fresh, cancelled = false)
        assertFalse(cache.isCurrent(oldA))
        assertFalse(cache.isCurrent(oldB))
        assertTrue(cache.isCurrent(freshA))
        cache.publish(oldA, value("late-A"), cancelled = false)
        cache.publish(oldB, value("late-B"), cancelled = false)
        assertNull(cache.lookup(oldA))
        assertNull(cache.lookup(oldB))
        assertNull(cache.lookup(cache.probe(b)))
        assertSame(fresh, cache.lookup(freshA))
        cache.clear()
        assertNull(cache.lookup(freshA))
        assertNull(cache.lookup(cache.probe(a)))

        val backendA = key("same source", "mermaid").copy(renderer = backend)
        val backendB = backendA.copy(renderer = backend.copy(version = "0.10.0-alpha.3"))
        val pendingA = cache.probe(backendA)
        val pendingB = cache.probe(backendB)
        val valueA = value("backend-A-layout")
        val valueB = value("backend-B-layout")
        cache.publish(pendingA, valueA, cancelled = false)
        assertNull("An A result cannot populate the B descriptor", cache.lookup(pendingB))
        cache.publish(pendingB, valueB, cancelled = false)
        assertTrue("Concurrent descriptors do not invalidate each other's tickets", cache.isCurrent(pendingA))
        assertSame(valueB, cache.lookup(pendingB))
        assertSame("Returning to unchanged A may reuse its completed layout", valueA, cache.lookup(cache.probe(backendA)))
        cache.clear()
        val currentA = cache.probe(backendA)
        val currentValue = value("current-backend-A")
        cache.publish(currentA, currentValue, cancelled = false)
        cache.publish(pendingA, value("late-backend-A"), cancelled = false)
        cache.publish(pendingB, value("late-backend-B"), cancelled = false)
        assertFalse(cache.isCurrent(pendingA)); assertFalse(cache.isCurrent(pendingB))
        assertNull(cache.lookup(pendingA)); assertNull(cache.lookup(pendingB))
        assertNull(cache.lookup(cache.probe(backendB)))
        assertSame(currentValue, cache.lookup(currentA))
    }

    @Test fun staleConfigurationMismatchCannotClearANewerGeneration() {
        val cache = DiagramSvgCache<String>(1024)
        val a = key("source", "mermaid", configuration = "A")
        val b = a.copy(configuration = "B")
        val otherB = key("other source", "dot", configuration = "B")
        val oldA = cache.probe(a)
        cache.publish(oldA, value("old-A"), cancelled = false)
        assertTrue(cache.isCurrent(oldA)) // The old lookup passes its initial generation check.

        cache.clear() // The configuration callback runs before that lookup checks resources.
        val freshB = cache.probe(b)
        val freshOtherB = cache.probe(otherB)
        val first = value("fresh-B")
        val second = value("fresh-other-B")
        cache.publish(freshB, first, cancelled = false)
        cache.publish(freshOtherB, second, cancelled = false)

        cache.clearIfCurrent(oldA) // The old lookup resumes and notices A no longer matches.
        assertTrue(cache.isCurrent(freshB))
        assertTrue(cache.isCurrent(freshOtherB))
        assertSame(first, cache.lookup(freshB))
        assertSame(second, cache.lookup(freshOtherB))

        cache.clearIfCurrent(freshB) // A mismatch in the current generation still invalidates it.
        assertFalse(cache.isCurrent(freshB))
        assertFalse(cache.isCurrent(freshOtherB))
        cache.publish(freshB, first, cancelled = false)
        cache.publish(freshOtherB, second, cancelled = false)
        assertNull(cache.lookup(freshB))
        assertNull(cache.lookup(freshOtherB))
        assertNull(cache.lookup(cache.probe(b)))
        assertNull(cache.lookup(cache.probe(otherB)))
    }

    @Test fun cancelledPublicationCannotInsertReplaceOrEvictEitherEntry() {
        val cache = DiagramSvgCache<String>(40)
        val dot = key("d", "dot")
        val mermaid = key("m", "mermaid")
        val dotValue = value("123456789") // 20 bytes including its one-character source.
        val mermaidValue = value("123456789")
        cache.publish(cache.probe(dot), dotValue, cancelled = true)
        assertNull(cache.lookup(cache.probe(dot)))
        cache.publish(cache.probe(dot), dotValue, cancelled = false)
        cache.publish(cache.probe(mermaid), mermaidValue, cancelled = false)
        val replacement = key("new", "dot")
        val large = value("12345678901234567") // 40 bytes, would evict Mermaid if accepted.
        assertTrue(cache.eligible(replacement, large))
        cache.publish(cache.probe(replacement), large, cancelled = true)
        cache.publish(cache.probe(dot), value("different"), cancelled = true)
        assertNull(cache.lookup(cache.probe(replacement)))
        assertSame(dotValue, cache.lookup(cache.probe(dot)))
        assertSame(mermaidValue, cache.lookup(cache.probe(mermaid)))

        val otherBackend = mermaid.copy(renderer = backend)
        val fullBudget = value("1234567890123456789") // 40 bytes with the same one-character source.
        assertTrue(cache.eligible(otherBackend, fullBudget))
        cache.publish(cache.probe(otherBackend), fullBudget, cancelled = true)
        assertNull(cache.lookup(cache.probe(otherBackend)))
        assertSame(dotValue, cache.lookup(cache.probe(dot)))
        assertSame(mermaidValue, cache.lookup(cache.probe(mermaid)))
    }

    @Test fun sharedBudgetCountsReplacementAndEvictsOnlyWhenNecessary() {
        val cache = DiagramSvgCache<String>(20)
        val dot = key("d", "dot")
        val mermaid = key("m", "mermaid")
        val dotValue = value("123456") // 14 bytes.
        val mermaidValue = value("12") // 6 bytes: together exactly the budget.
        cache.publish(cache.probe(dot), dotValue, cancelled = false)
        cache.publish(cache.probe(mermaid), mermaidValue, cancelled = false)
        assertSame(dotValue, cache.lookup(cache.probe(dot)))
        assertSame(mermaidValue, cache.lookup(cache.probe(mermaid)))

        val nextDot = key("d2", "dot")
        val nextDotValue = value("12345") // Still 14 bytes; the least recently accessed old Dot is evicted.
        cache.publish(cache.probe(nextDot), nextDotValue, cancelled = false)
        assertNull(cache.lookup(cache.probe(dot)))
        assertSame(nextDotValue, cache.lookup(cache.probe(nextDot)))
        assertSame(mermaidValue, cache.lookup(cache.probe(mermaid)))

        val nextMermaid = key("m2", "mermaid")
        val nextMermaidValue = value("123456") // 16 bytes; neither existing layout fits beside it.
        cache.publish(cache.probe(nextMermaid), nextMermaidValue, cancelled = false)
        assertNull(cache.lookup(cache.probe(nextDot)))
        assertNull(cache.lookup(cache.probe(mermaid)))
        assertSame(nextMermaidValue, cache.lookup(cache.probe(nextMermaid)))

        val full = key("full", "mermaid")
        val fullValue = value("123456") // One layout may use the entire 20-byte budget.
        assertTrue(cache.eligible(full, fullValue))
        cache.publish(cache.probe(full), fullValue, cancelled = false)
        assertSame(fullValue, cache.lookup(cache.probe(full)))
        cache.publish(cache.probe(dot), mermaidValue, cancelled = false)
        assertSame(mermaidValue, cache.lookup(cache.probe(dot)))
        assertNull(cache.lookup(cache.probe(full)))
    }

    @Test fun sourceAndBothDescriptionKindsAreChargedAsUtf16Payload() {
        val cache = DiagramSvgCache<String>(18)
        val source = "\uD83D\uDE42"
        assertEquals(2, source.length)
        val original = key(source, "dot")
        val exact = value("<svg/>", DiagramTextDescription.Available("x"))
        // Source 2 + SVG 6 + description 1 UTF-16 units = exactly 18 bytes.
        assertTrue(cache.eligible(original, exact))
        cache.publish(cache.probe(original), exact, cancelled = false)
        for ((candidateKey, candidateValue) in listOf(
            original.copy(source = source + "!") to exact,
            original to exact.copy(svg = DiagramSvgPayload.fromString("<svg/>!")),
            original to exact.copy(description = DiagramTextDescription.Available(source)),
            original to exact.copy(description = DiagramTextDescription.Unavailable(source)),
        )) {
            assertFalse(cache.eligible(candidateKey, candidateValue))
            cache.publish(cache.probe(candidateKey), candidateValue, cancelled = false)
            assertSame(exact, cache.lookup(cache.probe(original)))
        }
        val unavailable = exact.copy(description = DiagramTextDescription.Unavailable("x"))
        assertTrue(cache.eligible(original, unavailable))
        cache.publish(cache.probe(original), unavailable, cancelled = false)
        assertSame(unavailable, cache.lookup(cache.probe(original)))
    }

    @Test fun oversizedOrInvalidResultsPreserveBothExistingSlots() {
        val cache = DiagramSvgCache<String>(20)
        val dot = key("d", "dot")
        val mermaid = key("m", "mermaid")
        val dotValue = value("1234")
        val mermaidValue = value("abcd") // Each entry is 10 bytes.
        cache.publish(cache.probe(dot), dotValue, cancelled = false)
        cache.publish(cache.probe(mermaid), mermaidValue, cancelled = false)
        val invalid = listOf(
            dot to value("1234567890"), // 22 bytes including source: not eligible alone.
            dot to dotValue.copy(width = Float.NaN),
            dot to dotValue.copy(width = Float.POSITIVE_INFINITY),
            dot to dotValue.copy(width = 0f),
            dot to dotValue.copy(height = Float.NEGATIVE_INFINITY),
            dot to dotValue.copy(height = -1f),
            dot.copy(engine = "unsupported") to dotValue,
        )
        for ((candidateKey, candidateValue) in invalid) {
            assertFalse(cache.eligible(candidateKey, candidateValue))
            cache.publish(cache.probe(candidateKey), candidateValue, cancelled = false)
            assertSame(dotValue, cache.lookup(cache.probe(dot)))
            assertSame(mermaidValue, cache.lookup(cache.probe(mermaid)))
        }
        for (budget in listOf(0L, -1L)) {
            val disabled = DiagramSvgCache<String>(budget)
            assertFalse(disabled.eligible(dot, dotValue))
            disabled.publish(disabled.probe(dot), dotValue, cancelled = false)
            assertNull(disabled.lookup(disabled.probe(dot)))
        }
    }

    @Test fun acceptedLargePayloadHasNoSeparatePerEngineSizeCutoff() {
        val cache = DiagramSvgCache<String>(512L * 1024)
        val dot = key("d", "dot")
        val large = value("x".repeat(128 * 1024)) // 262,146 payload bytes, above the discarded V1 cap.
        assertTrue(cache.eligible(dot, large))
        cache.publish(cache.probe(dot), large, cancelled = false)
        assertSame(large, cache.lookup(cache.probe(dot)))
    }

    @Test fun sameEngineAccessKeepsAThroughBAndEvictsBForAThirdKey() {
        val cache = DiagramSvgCache<String>(1024)
        val a = cache.probe(key("A", "mermaid"))
        val b = cache.probe(key("B", "mermaid"))
        val third = cache.probe(key("third", "dot"))
        val aValue = value("A-layout", producer = 21)
        val bValue = value("B-layout", producer = 22)
        val thirdValue = value("third-layout", producer = 23)
        cache.publish(a, aValue, cancelled = false)
        cache.publish(b, bValue, cancelled = false)
        val borrowed = cache.lookup(a)!! // A -> B -> A promotes A without another publication.
        assertSame(aValue, borrowed)
        cache.publish(third, thirdValue, cancelled = false)
        assertNull(cache.lookup(b))
        assertSame(aValue, cache.lookup(a))
        assertSame(thirdValue, cache.lookup(third))
        cache.clear()
        assertEquals("A-layout", borrowed.svg.openStream().reader(Charsets.UTF_8).readText())
        assertEquals(21, borrowed.producerJobId!!)
        assertEquals(DiagramTextDescription.Available(""), borrowed.description)
    }

    @Test fun exactKeyReplacementChargesOnlyTheReplacementAndUsesOneSlot() {
        val cache = DiagramSvgCache<String>(20)
        val a = cache.probe(key("a", "mermaid"))
        val b = cache.probe(key("b", "mermaid"))
        val c = cache.probe(key("c", "mermaid"))
        val original = value("123456", producer = 31) // 14 bytes.
        val replacement = value("1234", producer = 32) // 10 bytes.
        val small = value("12", producer = 33) // 6 bytes.
        cache.publish(a, original, cancelled = false)
        cache.publish(b, small, cancelled = false) // Exactly the 20-byte shared budget.
        cache.publish(a, replacement, cancelled = false)
        assertSame(replacement, cache.lookup(a))
        assertEquals(32, cache.lookup(a)!!.producerJobId!!)
        cache.publish(a, replacement, cancelled = false) // Replacing the most-recent key also keeps B.
        assertSame(small, cache.lookup(b)) // B survives; replacement was not charged twice.
        cache.publish(c, replacement, cancelled = false)
        assertNull(cache.lookup(a)) // B was accessed last; three keys still occupy only two slots.
        assertSame(small, cache.lookup(b))
        assertSame(replacement, cache.lookup(c))
    }

    @Test fun missesAndRejectedPublicationsDoNotChangeAccessOrder() {
        for (rejected in 0..5) {
            val cache = DiagramSvgCache<String>(40)
            val aKey = key("a", "mermaid")
            val staleA = cache.probe(aKey)
            cache.clear()
            val a = cache.probe(aKey)
            val b = cache.probe(key("b", "mermaid"))
            val c = cache.probe(key("c", "mermaid"))
            val aValue = value("A", producer = 41)
            val bValue = value("B", producer = 42)
            val cValue = value("C", producer = 43)
            cache.publish(a, aValue, cancelled = false)
            cache.publish(b, bValue, cancelled = false)
            when (rejected) {
                0 -> assertNull(cache.lookup(cache.probe(aKey.copy(source = "a!"))))
                1 -> assertNull(cache.lookup(staleA))
                2 -> cache.publish(staleA, cValue, cancelled = false)
                3 -> cache.publish(a, cValue, cancelled = true)
                4 -> cache.publish(a, value("x".repeat(20)), cancelled = false) // 42 > 40 bytes.
                5 -> cache.publish(a, aValue.copy(width = Float.NaN), cancelled = false)
            }
            // No successful lookup before this third insertion: none of the rejected operations promotes A.
            cache.publish(c, cValue, cancelled = false)
            assertNull("Rejected operation $rejected changed recency", cache.lookup(a))
            assertSame(bValue, cache.lookup(b))
            assertSame(cValue, cache.lookup(c))
        }
    }

    @Test fun capturedFontFingerprintSeparatesLayoutsWithinOneBackendAndGeneration() {
        val cache = DiagramSvgCache<String>(1024)
        val backend = DiagramBackendIdentity("owned-native", "fixture-1", 1, 1)
        val firstFingerprint = "a".repeat(64)
        val secondFingerprint = "b".repeat(64)
        val firstIdentity = DiagramLayoutIdentity(backend, firstFingerprint)
        // The facade passes DiagramLayoutIdentity through Key.renderer, not Configuration.
        val firstKey = key("same source", "mermaid").copy(renderer = firstIdentity)
        val secondKey = firstKey.copy(renderer = DiagramLayoutIdentity(backend, secondFingerprint))
        val firstUsage = fontUsage("usage-A", firstFingerprint)
        val secondUsage = fontUsage("usage-B", secondFingerprint)
        assertEquals(firstUsage.generation, secondUsage.generation)
        val first = value("layout-A").copy(fontUsage = firstUsage)
        val second = value("layout-B").copy(fontUsage = secondUsage)
        val capturedFirst = cache.probe(firstKey)
        cache.publish(capturedFirst, first, cancelled = false)

        val equivalent = firstKey.copy(renderer = DiagramLayoutIdentity(backend.copy(), String(firstFingerprint.toCharArray())))
        assertSame("Equivalent captured identities can reuse the layout", first, cache.lookup(cache.probe(equivalent)))
        assertNull("A different plan in the same generation must miss", cache.lookup(cache.probe(secondKey)))
        assertNull(cache.lookup(cache.probe(firstKey.copy(renderer = DiagramLayoutIdentity(backend, null)))))
        assertNull(cache.lookup(cache.probe(firstKey.copy(renderer = DiagramLayoutIdentity(
            backend.copy(version = "fixture-2"), firstFingerprint)))))

        cache.publish(cache.probe(secondKey), second, cancelled = false)
        assertSame(first, cache.lookup(capturedFirst))
        assertSame(firstUsage, cache.lookup(cache.probe(equivalent))!!.fontUsage)
        assertSame(second, cache.lookup(cache.probe(secondKey)))
        assertSame(secondUsage, cache.lookup(cache.probe(secondKey))!!.fontUsage)
        assertEquals(firstFingerprint, cache.lookup(capturedFirst)!!.fontUsage!!.planFingerprint)
        assertEquals(secondFingerprint, cache.lookup(cache.probe(secondKey))!!.fontUsage!!.planFingerprint)

        cache.clear()
        assertFalse(cache.isCurrent(capturedFirst))
        cache.publish(capturedFirst, first, cancelled = false)
        assertNull(cache.lookup(capturedFirst))
        assertNull(cache.lookup(cache.probe(firstKey)))
        assertNull(cache.lookup(cache.probe(secondKey)))
    }

    @Test fun interactiveGeometryCannotReuseAThumbnailLayoutWithTheSameFonts() {
        for (engine in listOf("dot", "mermaid")) {
            val cache = DiagramSvgCache<String>(1024)
            val identity = DiagramLayoutIdentity(backend, "a".repeat(64))
            val thumbnail = key("same source", engine).copy(renderer = identity)
            val interactive = thumbnail.copy(renderer = identity.copy(selectionMode = DiagramSelectionMode.SELECTION))
            val visual = value("same visible paint", producer = 1)
            val selectable = visual.copy(producerJobId = 2)
            val thumbnailTicket = cache.probe(thumbnail)
            val interactiveTicket = cache.probe(interactive)
            cache.publish(thumbnailTicket, visual, cancelled = false)
            assertNull("A visual-only cache entry cannot satisfy a selection request", cache.lookup(interactiveTicket))
            cache.publish(interactiveTicket, selectable, cancelled = true)
            assertSame("A cancelled interactive request leaves the visual entry usable", visual, cache.lookup(thumbnailTicket))
            assertNull(cache.lookup(interactiveTicket))
            cache.publish(interactiveTicket, selectable, cancelled = false)
            assertSame(selectable, cache.lookup(cache.probe(interactive.copy(renderer = identity.copy(
                selectionMode = DiagramSelectionMode.SELECTION)))))
            assertSame("Both modes remain independently keyed", visual, cache.lookup(thumbnailTicket))
            cache.clear()
            cache.publish(interactiveTicket, selectable, cancelled = false)
            assertNull(cache.lookup(cache.probe(interactive)))
        }
    }

    @Test fun fontUsageWireIsChargedAsUtf16PayloadAndOversizeCannotReplace() {
        val cache = DiagramSvgCache<String>(24)
        val supplementary = "\uD83D\uDE42"
        val original = key(supplementary, "mermaid")
        val wire = "A" + supplementary
        val usage = fontUsage(wire)
        assertEquals(3, wire.length)
        assertEquals(6L, usage.retainedUtf16Bytes)
        val exact = value("<svg/>", DiagramTextDescription.Available("x")).copy(fontUsage = usage)
        // Source 2 + SVG 6 + description 1 + usage 3 UTF-16 units = exactly 24 bytes.
        assertTrue(cache.eligible(original, exact))
        cache.publish(cache.probe(original), exact, cancelled = false)
        assertSame(usage, cache.lookup(cache.probe(original))!!.fontUsage)

        for (longer in listOf(wire + "!", supplementary + supplementary)) {
            val oversized = exact.copy(fontUsage = fontUsage(longer))
            assertEquals(4, longer.length)
            assertFalse(cache.eligible(original, oversized))
            cache.publish(cache.probe(original), oversized, cancelled = false)
            assertSame(exact, cache.lookup(cache.probe(original)))
        }
        val unavailable = exact.copy(description = DiagramTextDescription.Unavailable("x"))
        assertTrue(cache.eligible(original, unavailable))
        cache.publish(cache.probe(original), unavailable, cancelled = false)
        assertSame(unavailable, cache.lookup(cache.probe(original)))
        assertSame(usage, cache.lookup(cache.probe(original))!!.fontUsage)
    }

    @Test fun rasterFontProofIsBoundToTheCachedLayoutAndRetainsObservedAliases() {
        val original = fontUsage("wire")
        val proved = DiagramFontUsage(original.generation, original.planFingerprint, original.usedAliases,
            original.wire, rasterFontsUnused = true)
        val cache = DiagramSvgCache<String>(1024)
        val key = key("same source", "mermaid")
        val ticket = cache.probe(key)
        cache.publish(ticket, value("<svg/>").copy(fontUsage = proved), cancelled = false)
        val hit = requireNotNull(cache.lookup(cache.probe(key))?.fontUsage)
        assertTrue(hit.rasterFontsUnused)
        assertEquals(original.usedAliases, hit.usedAliases)
        cache.publish(ticket, value("<svg/>").copy(fontUsage = original), cancelled = false)
        assertFalse(requireNotNull(cache.lookup(ticket)?.fontUsage).rasterFontsUnused)
    }

    @Test fun sharedBudgetIncludesFontUsageAcrossReplacementAndEviction() {
        val cache = DiagramSvgCache<String>(20)
        val a = cache.probe(key("a", "mermaid"))
        val b = cache.probe(key("b", "dot"))
        val c = cache.probe(key("c", "mermaid"))
        val usage = fontUsage("A\uD83D\uDE42")
        val original = value("v").copy(fontUsage = usage) // Source 2 + SVG 2 + usage 6 = 10 bytes.
        val other = value("1234") // 10 bytes without usage: together exactly 20.
        cache.publish(a, original, cancelled = false)
        cache.publish(b, other, cancelled = false)
        assertSame(original, cache.lookup(a))
        assertSame(other, cache.lookup(b))

        val replacement = original.copy(fontUsage = fontUsage("A")) // 6 bytes, not 10 plus 6.
        cache.publish(a, replacement, cancelled = false)
        assertSame(replacement, cache.lookup(a))
        assertSame(other, cache.lookup(b)) // B is now the most recent other entry.
        val withUsage = value("123").copy(fontUsage = usage) // 14 bytes; B cannot fit beside it.
        assertTrue(cache.eligible(c.key, withUsage))
        cache.publish(c, withUsage, cancelled = false)
        assertNull(cache.lookup(a))
        assertNull("Usage is part of the shared budget, not only individual eligibility", cache.lookup(b))
        assertSame(withUsage, cache.lookup(c))

        val withoutUsage = withUsage.copy(fontUsage = null) // 8 bytes; B can now fit beside it.
        cache.publish(c, withoutUsage, cancelled = false)
        cache.publish(b, other, cancelled = false)
        assertSame(withoutUsage, cache.lookup(c))
        assertSame(other, cache.lookup(b))
    }

    // Synthetic wire exercises retention/accounting only; report parsing and plan validation are separate.
    private fun fontUsage(wire: String, fingerprint: String = "a".repeat(64)) =
        DiagramFontUsage("0".repeat(64), fingerprint, setOf("alldoc-font-" + "1".repeat(64)), wire)

    private fun key(source: String, engine: String, configuration: String = "normal") =
        DiagramSvgCache.Key(source, engine, configuration, renderer)

    private fun value(svg: String, description: DiagramTextDescription = DiagramTextDescription.Available(""),
        producer: Int? = null) = ReusableDiagramSvg(DiagramSvgPayload.fromString(svg), 80f, 40f, description, producer)
}
