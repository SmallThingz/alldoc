package app.smallthingz.alldoc.core

import java.util.concurrent.CancellationException
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

class DocumentReadPolicyTest {
    @Test fun importerAndMarkdownShareTheSameTextBound() {
        assertEquals(512 * 1024, DocumentReadPolicy.TEXT_LIMIT)
        assertEquals(DocumentReadPolicy.TEXT_LIMIT, DocumentParser.TEXT_LIMIT)
    }

    @Test fun legacyFacadeRetainsHiddenAndUntilFoundRules() {
        val html = "<p>visible</p><div hidden>secret</div>" +
            "<div hidden='UnTiL-FoUnD'>searchable<span hidden>nested secret</span></div>" +
            "<p hidden='until-fınd'>not an ASCII token</p>"
        val markdown = Jsoup.parseBodyFragment(html).body()
        val importer = markdown.clone()
        DocumentReadPolicy.removeHiddenSubtrees(markdown) { false }
        DocumentParser.removeHiddenSubtrees(importer) { false }
        assertEquals("visible searchable", markdown.text())
        assertEquals(markdown.outerHtml(), importer.outerHtml())
    }

    @Test fun cancellationPrecedesDomMutationThroughEitherCaller() {
        for (remove in listOf(DocumentReadPolicy::removeHiddenSubtrees, DocumentParser::removeHiddenSubtrees)) {
            val root = Jsoup.parseBodyFragment("<p hidden>unchanged</p>").body()
            val original = root.outerHtml()
            assertThrows(CancellationException::class.java) { remove(root) { true } }
            assertEquals(original, root.outerHtml())
        }
    }

    @Test fun threadInterruptionIsNotClearedAndShortCircuitsThePredicate() {
        assertFalse(Thread.currentThread().isInterrupted)
        try {
            Thread.currentThread().interrupt()
            for (check in listOf(DocumentReadPolicy::check, DocumentParser::check)) {
                var called = false
                assertThrows(CancellationException::class.java) { check { called = true; false } }
                assertFalse(called)
                assertTrue(Thread.currentThread().isInterrupted)
            }
        } finally {
            Thread.interrupted()
        }
    }
}
