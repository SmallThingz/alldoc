package app.smallthingz.alldoc.ui

import android.graphics.PointF
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.engine.PageSearchBounds
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.PageTextSelection
import app.smallthingz.alldoc.engine.TextBoundary
import app.smallthingz.alldoc.engine.TextBox
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test

class AdaptiveSlideGeometryTest {
    private fun onMain(block: () -> Unit) {
        var result: Result<Unit>? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync { result = runCatching(block) }
        checkNotNull(result).getOrThrow()
    }

    @Test fun changingEitherSelectedPageRetiresCopyAndOldBoxes() = onMain {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var left = .1f
        fun page(index: Int): PageText {
            val text = if (index == 0) "A B" else "C D"
            return PageText(text, listOf(TextBox(0, 1, left, .2f, left + .15f, .4f),
                TextBox(2, 3, .7f, .2f, .85f, .4f)))
        }
        val controller = NativePageSelectionController(scope, 42, { true }, ::page,
            { _, _ -> fail("Expected measured text") }, null, {}, {})
        try {
            val scale = PointF(1f, 1f)
            assertTrue(controller.beginWord(0, PointF(.8f, .3f), PointF(), scale))
            controller.moveTo(1, PointF(.8f, .3f), scale, release = true)
            assertEquals("B\nC D", controller.copyText)
            controller.clearIfGeometryChanged { it == 2 }
            assertTrue(controller.canCopy)
            controller.clearIfGeometryChanged { it == 0 }
            assertNull(controller.copyText)
            assertNull(controller.rangeOn(1))
            left = .4f
            assertTrue(controller.beginWord(0, PointF(.45f, .3f), PointF(), scale))
            controller.endStationaryWord()
            assertEquals("A", controller.copyText)
            assertEquals(.4f, requireNotNull(controller.rangeOn(0)).boxes.first().left, 0f)
            controller.clearIfGeometryChanged { it == 0 }
            assertFalse(controller.canCopy)
        } finally { controller.close(); scope.cancel() }
    }

    @Test fun replacingGeometryRetiresPendingPointRequestBeforeCopy() = onMain {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val result = CompletableDeferred<PageTextSelection?>()
        var requests = 0
        val controller = NativePageSelectionController(scope, 42, { true }, { null }, { _, _ -> },
            { _, _, _, _ -> requests++; withContext(NonCancellable) { result.await() } }, {}, {})
        try {
            assertTrue(controller.beginWord(1, PointF(.2f, .3f), PointF(), PointF(1f, 1f)))
            assertEquals(1, requests)
            val old = controller.selectionGeneration
            controller.clearIfGeometryChanged { it == 1 }
            assertTrue(controller.selectionGeneration > old)
            result.complete(PageTextSelection("old", listOf(TextBox(0, 3, .1f, .2f, .4f, .4f)),
                TextBoundary(0, .1f, .4f), TextBoundary(3, .4f, .4f)))
            assertNull(controller.selection)
            assertNull(controller.copyText)
        } finally { controller.close(); scope.cancel() }
    }

    @Test fun preNavigationMatchCannotPlaceOrDrawAfterAppearanceRoundTrip() {
        val cold = ReaderPageSearchHighlight(3, listOf(PageSearchBounds(.1f, .2f, .3f, .4f)))
        val warm = cold.copy(boxes = listOf(PageSearchBounds(.5f, .2f, .7f, .4f)), geometryRevision = 1)
        assertTrue(cold.matchesGeometry(0, 0))
        assertFalse(cold.matchesGeometry(0, 1)) // Model published before the next view bind.
        assertFalse(cold.matchesGeometry(1, 1))
        assertTrue(warm.matchesGeometry(1, 1))
        assertFalse(warm.matchesGeometry(2, 2))
        assertFalse(cold.matchesGeometry(2, 2)) // Back to authored with the original null base.
    }
}
