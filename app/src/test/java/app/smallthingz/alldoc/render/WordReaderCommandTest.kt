package app.smallthingz.alldoc.render

import app.smallthingz.alldoc.engine.PageRegion
import org.junit.Assert.*
import org.junit.Test

/** Pure unexecuted proposal: no process, filesystem, Android device or simulated session lease. */
class WordReaderCommandTest {
    private val owner = Any()
    private val palette = DocRenderCore.WordReaderPalette(0xff091018.toInt(), 0xffeee6db.toInt())
    private val input = "/owned source/--word-reader-v1 document.docx"
    private val output = "/owned scratch/reader receipt"
    private val region = PageRegion(.125f, .25f, .875f, .75f, 1000, 2000)

    private fun stamp(path: String = input, page: Int = 0, generation: Long = 7,
        source: String = "admitted-input-A", token: Any = owner, fonts: String = "fonts-A",
        colors: DocRenderCore.WordReaderPalette = palette): WordReaderStamp =
        WordReaderStamp(path, DocRenderCore.ViewState(page, generation, source), token, fonts, colors)

    // Typed unit fixtures only: no synthetic decode, lease or native-render success claimed.
    private fun context(stamp: WordReaderStamp, applied: Boolean = true) =
        DocRenderCore.WordReaderContext(stamp.owner, stamp.state.sourceKey, stamp.state.generation,
            stamp.state.page, stamp.fontGeneration, stamp.palette, applied, stamp.state.page + 1)

    private fun retained(stamp: WordReaderStamp, applied: Boolean = true) =
        WordReaderRetainedBase.bind(WordReaderCommand.Full(stamp, output, 1400), context(stamp, applied))

    @Test fun fullUsesExactlyTheAgreedSevenTokensAndOpaqueHex() {
        val captured = stamp()
        val command = WordReaderCommand.Full(captured, output, 1400)
        assertSame(captured, command.stamp)
        assertEquals(listOf("--word-reader-v1", input, output, "1400", "0", "ff091018", "ffeee6db"),
            command.arguments())
        assertEquals(8, command.arguments().size + 1) // Native argc includes executable.
    }

    @Test fun fractionalDetailUsesTwelveTokensForBothBaseDecisions() {
        val captured = stamp()
        for (applied in listOf(false, true)) {
            val bound = retained(captured, applied)
            val command = WordReaderCommand.Detail(bound, output, region)
            assertSame(bound, command.base)
            assertSame(captured, command.stamp)
            assertEquals(applied, command.base.context.semanticApplied)
            assertEquals(listOf("--word-reader-region-v1", input, output, "0",
                "0.125", "0.25", "0.875", "0.75", "1000", "2000", "ff091018", "ffeee6db"),
                command.arguments())
            assertEquals(13, command.arguments().size + 1)
        }
    }

    @Test fun capturedValuesRemainIndependentOfLaterRequestSelection() {
        var selected = stamp()
        val queued = WordReaderCommand.Full(selected, output, 1400)
        val tokens = queued.arguments()
        selected = stamp(path = "/owned source/other.docx", generation = 8, source = "admitted-input-B",
            token = Any(), fonts = "fonts-B", colors = DocRenderCore.WordReaderPalette(-1, 0xff000000.toInt()))
        val later = WordReaderCommand.Full(selected, "/owned scratch/later", 2800)
        assertSame(owner, queued.stamp.owner)
        assertEquals("admitted-input-A", queued.stamp.state.sourceKey)
        assertEquals("fonts-A", queued.stamp.fontGeneration)
        assertEquals(7L, queued.stamp.state.generation)
        assertEquals(palette, queued.stamp.palette)
        assertEquals(tokens, queued.arguments())
        assertNotEquals(queued.arguments(), later.arguments())
    }

    @Test fun detailUsesExistingContextMatchForEveryIdentityComponent() {
        val decoded = context(stamp())
        val changed = listOf(stamp(token = Any()), stamp(source = "other-input"), stamp(generation = 8),
            stamp(page = 1), stamp(fonts = "fonts-B"),
            stamp(colors = DocRenderCore.WordReaderPalette(-1, 0xff000000.toInt())))
        for (capture in changed) {
            assertFalse(capture.matches(decoded))
            assertThrows(IllegalArgumentException::class.java) {
                WordReaderRetainedBase.bind(WordReaderCommand.Full(capture, output, 1400), decoded)
            }
        }
        val queued = WordReaderCommand.Full(stamp(), output, 1400)
        val bound = WordReaderRetainedBase.bind(queued, decoded)
        assertSame(queued, bound.full)
        assertSame(decoded, bound.context)
    }

    @Test fun changedInputPathWithSameContextKeysCannotReplaceTheBoundDetailInput() {
        val queued = WordReaderCommand.Full(stamp(), output, 1400)
        val decoded = context(queued.stamp)
        val bound = WordReaderRetainedBase.bind(queued, decoded)
        val changedPath = stamp(path = "/owned source/other.docx")
        // Baseline gap witness: raw WDR1 context matches even though the path changed.
        assertTrue(changedPath.matches(decoded))
        val later = WordReaderCommand.Full(changedPath, "/owned scratch/later", 1400)
        assertNotEquals(queued.arguments()[1], later.arguments()[1])
        // Detail no longer accepts that independent stamp or raw context.
        val detail = WordReaderCommand.Detail(bound, output, region)
        assertSame(queued, detail.base.full)
        assertSame(queued.stamp, detail.stamp)
        assertEquals(input, detail.arguments()[1])
        assertNotEquals(later.arguments()[1], detail.arguments()[1])
    }

    @Test fun zoomRefinementDoesNotRewriteTheRetainedBasePolicyStamp() {
        val baseStamp = stamp(generation = 7)
        val queued = WordReaderCommand.Full(baseStamp, output, 1400)
        val decoded = context(baseStamp)
        val bound = WordReaderRetainedBase.bind(queued, decoded)
        val newerFullRequest = WordReaderCommand.Full(stamp(generation = 8), output, 2800)
        val detail = WordReaderCommand.Detail(bound, output, region)
        assertSame(queued, detail.base.full)
        assertSame(baseStamp, detail.stamp)
        assertEquals(7L, detail.stamp.state.generation)
        assertEquals(8L, newerFullRequest.stamp.state.generation)
        assertThrows(IllegalArgumentException::class.java) {
            WordReaderRetainedBase.bind(newerFullRequest, decoded)
        }
        // This does not simulate UI publication: its separate detail-generation gate is still required.
    }

    @Test fun fullSideAndPageBoundsMatchNativeContract() {
        for (side in listOf(128, 2800)) for (page in listOf(0, 1023)) {
            val tokens = WordReaderCommand.Full(stamp(page = page), output, side).arguments()
            assertEquals(side.toString(), tokens[3])
            assertEquals(page.toString(), tokens[4])
        }
        for (side in listOf(127, 2801)) assertThrows(IllegalArgumentException::class.java) {
            WordReaderCommand.Full(stamp(), output, side)
        }
        assertThrows(IllegalArgumentException::class.java) { stamp(page = 1024) }
    }

    @Test fun detailSerializesValidExactPixelBudget() {
        val captured = stamp()
        val exactBudget = PageRegion(0f, 0f, 1f, 1f, 4000, 2000)
        val bound = retained(captured)
        val tokens = WordReaderCommand.Detail(bound, output, exactBudget).arguments()
        assertEquals(listOf("4000", "2000"), tokens.subList(8, 10))
    }

    @Test fun pathsRemainWholeTokensAndOnlyLexicalSeparationIsClaimed() {
        val captured = stamp(path = " source with spaces ")
        val tokens = WordReaderCommand.Full(captured, " --print ", 128).arguments()
        assertEquals(" source with spaces ", tokens[1])
        assertEquals(" --print ", tokens[2])
        for (path in listOf("", "bad\u0000path")) {
            assertThrows(IllegalArgumentException::class.java) { stamp(path = path) }
            assertThrows(IllegalArgumentException::class.java) { WordReaderCommand.Full(stamp(), path, 128) }
        }
        assertThrows(IllegalArgumentException::class.java) { WordReaderCommand.Full(stamp(), input, 128) }
        assertThrows(IllegalArgumentException::class.java) {
            WordReaderCommand.Detail(retained(stamp()), input, region)
        }
    }

    @Test fun stampRejectsBlankSourceOrFontIdentity() {
        assertThrows(IllegalArgumentException::class.java) { stamp(source = " ") }
        assertThrows(IllegalArgumentException::class.java) { stamp(fonts = "") }
    }

    @Test fun returnedTokensCannotAcquireAnExtraOperationOrArgument() {
        val command = WordReaderCommand.Full(stamp(), output, 1400)
        val tokens = command.arguments()
        assertThrows(UnsupportedOperationException::class.java) {
            (tokens as MutableList<String>).add("--print")
        }
        assertThrows(UnsupportedOperationException::class.java) {
            (tokens as MutableList<String>)[0] = "--text"
        }
        assertEquals("--word-reader-v1", command.arguments().first())
        assertEquals(7, command.arguments().size)
    }
}
