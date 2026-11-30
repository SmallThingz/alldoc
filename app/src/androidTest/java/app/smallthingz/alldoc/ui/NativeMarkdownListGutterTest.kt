package app.smallthingz.alldoc.ui

import android.graphics.Color
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.text.Layout
import android.os.SystemClock
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.text.style.LeadingMarginSpan
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.state.TextPosition
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test

class NativeMarkdownListGutterTest {
    @Test fun largeTextKeepsBodySpaceAsNarrowReaderReflows() {
        val document = MarkdownDocument.parse("100000000. First paragraph\n\n           Continuation paragraph")
        val first = document.blocks.first()
        val continuation = document.blocks.last()
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 40f }
        for (width in listOf(180, 240)) {
            val maxMargin = width - 40
            fun layout(block: app.smallthingz.alldoc.core.MarkdownBlock): Pair<StaticLayout, Int> {
                val content = nativeMarkdownText(block, "Body", Color.BLACK, 40f, maxMargin) {}
                val margin = content.getSpans(0, content.length, LeadingMarginSpan::class.java).single().getLeadingMargin(true)
                return StaticLayout.Builder.obtain(content, 0, content.length, paint, width).setIncludePad(false).build() to margin
            }
            val (firstLayout, firstMargin) = layout(first)
            val (continuationLayout, continuationMargin) = layout(continuation)
            assertEquals(firstMargin, continuationMargin)
            assertTrue("The gutter must leave at least one body glyph visible", firstMargin <= maxMargin)
            assertEquals(firstLayout.getPrimaryHorizontal(0), continuationLayout.getPrimaryHorizontal(0), 1f)
            assertTrue(firstLayout.getPrimaryHorizontal(0) < width)
        }
    }

    @Test fun rtlWideMarkerDrawsInsideTheLeadingGutter() {
        val block = MarkdownDocument.parse("100000000. First paragraph").blocks.first()
        val content = nativeMarkdownText(block, "אבגדה", Color.BLACK, 32f) {}
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 32f }
        val layout = StaticLayout.Builder.obtain(content, 0, content.length, paint, 500)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL).setTextDirection(TextDirectionHeuristics.RTL)
            .setIncludePad(false).build()
        val margin = content.getSpans(0, content.length, LeadingMarginSpan::class.java).single().getLeadingMargin(true)
        val bitmap = Bitmap.createBitmap(500, layout.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        try {
            layout.draw(Canvas(bitmap))
            var markerInk = 0
            for (y in 0 until bitmap.height) for (x in (bitmap.width - margin).coerceAtLeast(0) until bitmap.width) {
                if (Color.alpha(bitmap.getPixel(x, y)) != 0) markerInk++
            }
            assertTrue("RTL list marker must draw inside its visible leading gutter", markerInk > 0)
        } finally { bitmap.recycle() }
    }

    @Test fun wideListMarkerKeepsContinuationAlignedAndAccessibleOnce() {
        val document = MarkdownDocument.parse("100000000. First paragraph\n\n           Continuation paragraph")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        lateinit var view: NativeReaderTextView
        launchReaderTestActivity().use { scenario ->
            try {
                scenario.onActivity { activity ->
                    view = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks(
                        onPosition = { _, _ -> }, onScrollEnd = {}, onLink = { _, _ -> }, onSearchResult = { _, _, _ -> },
                    ))
                    activity.setContentView(view)
                    view.bind(NativeReaderTextState(1, null, document, false, TextPosition(), Color.BLACK, Color.WHITE, "", true))
                }
                await(scenario) { text(view, "First paragraph")?.layout != null && text(view, "Continuation paragraph")?.layout != null }
                scenario.onActivity {
                    val first = requireNotNull(text(view, "First paragraph"))
                    val continuation = requireNotNull(text(view, "Continuation paragraph"))
                    fun margin(row: TextView): Int = (row.text as Spanned)
                        .getSpans(0, row.text.length, LeadingMarginSpan::class.java).single().getLeadingMargin(true)
                    assertEquals("Continuation uses the same authored marker gutter", margin(first), margin(continuation))
                    assertTrue("Wide marker needs more than the default indentation", margin(first) > 28 * first.resources.displayMetrics.density)
                    assertEquals(first.layout.getPrimaryHorizontal(0), continuation.layout.getPrimaryHorizontal(0), 1f)
                    val firstLabel = AccessibilityNodeInfoCompat.wrap(first.createAccessibilityNodeInfo()).stateDescription?.toString().orEmpty()
                    val secondLabel = AccessibilityNodeInfoCompat.wrap(continuation.createAccessibilityNodeInfo()).stateDescription?.toString().orEmpty()
                    assertTrue("The list marker must be announced", "100000000." in firstLabel)
                    assertFalse("The continuation must not repeat the marker", "100000000." in secondLabel)
                }
            } finally {
                scenario.onActivity { view.dispose() }
                scope.cancel()
            }
        }
    }
    private fun text(view: View, marker: String): TextView? {
        if (view is TextView && view.isShown && marker in view.text) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) text(view.getChildAt(i), marker)?.let { return it }
        return null
    }
    private fun await(scenario: ActivityScenario<ReaderTestActivity>, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (true) {
            var ready = false
            scenario.onActivity { ready = condition() }
            if (ready) return
            assertTrue("Timed out waiting for list layout", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(25)
        }
    }
}
