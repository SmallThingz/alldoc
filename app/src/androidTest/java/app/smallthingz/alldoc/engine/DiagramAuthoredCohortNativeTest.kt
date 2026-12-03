package app.smallthingz.alldoc.engine

import android.content.Context
import android.graphics.Bitmap
import android.os.CancellationSignal
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real native session regression for the independent Original and declined dark fit owners. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 30)
class DiagramAuthoredCohortNativeTest {
    private fun pixels(bitmap: Bitmap) = IntArray(bitmap.width * bitmap.height).also {
        bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    }

    @Test fun ordinaryGraphvizAuthoredDeclineMatchesIndependentOriginal() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val signal = CancellationSignal()
        val original = ThemeSettings(ReadingMode.ORIGINAL, paper = false, tint = false)
        val dark = ThemeSettings(ReadingMode.ADAPTIVE, paper = false, tint = false)
        val sources = listOf(
            "digraph { A [label=\"Start\",style=filled,fillcolor=\"#20D060\",fontcolor=\"#20232a\"]; B [label=\"Review\"]; A -> B; }\n",
            "digraph { A [label=\"Start\",fontcolor=\"#20232a\"]; B [label=\"Review\"]; A -> B; }\n",
        )
        for (source in sources) {
            val document = MarkdownDocument.diagram(source, "dot").toDocument().copy(format = "graphviz")
            fun session() = DiagramSession(context, "authored.dot", "application/octet-stream", document, signal)
            session().use { ordinary ->
                val expected = ordinary.renderPage(0, 1080, original, signal)
                try {
                    session().use { declined ->
                        val beforeText = declined.text(signal)
                        val beforeJson = declined.json(signal)
                        val actual = declined.renderPage(0, 1080, dark, signal)
                        try {
                            assertEquals(expected.width, actual.width)
                            assertEquals(expected.height, actual.height)
                            assertArrayEquals("Declined dark fit must retain independent Original pixels",
                                pixels(expected), pixels(actual))
                            val context = requireNotNull(declined.pageThemeContext(0, dark, signal))
                            val detail = requireNotNull(declined.renderRegionWithContext(0,
                                PageRegion(0f, 0f, 1f, 1f, actual.width, actual.height), dark, signal, context))
                            try { assertArrayEquals("Declined fit/detail owner must agree", pixels(actual), pixels(detail)) }
                            finally { detail.recycle() }
                        } finally { actual.recycle() }
                        // Copy may use the existing explicit selection route, but must retain
                        // valid geometry and must not replace the ordinary fitted owner.
                        val copy = requireNotNull(declined.renderPageWithLabels(0, 1080, dark, signal))
                        try { assertTrue(copy.labels.text.contains("Start") && copy.labels.text.contains("Review")) }
                        finally { copy.bitmap.recycle() }
                        for (appearance in listOf(dark, original, dark)) {
                            val returned = declined.renderPage(0, 1080, appearance, signal)
                            try { assertArrayEquals("Copy and appearance transitions must retain the ordinary fit",
                                pixels(expected), pixels(returned)) }
                            finally { returned.recycle() }
                        }
                        assertEquals(beforeText, declined.text(signal))
                        assertEquals(beforeJson, declined.json(signal))
                    }
                } finally { expected.recycle() }
            }
        }
    }
}
