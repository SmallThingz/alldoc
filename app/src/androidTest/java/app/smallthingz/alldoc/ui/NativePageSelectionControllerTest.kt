package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.os.CancellationSignal
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.engine.PageSelectionContext
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.PageTextScope
import app.smallthingz.alldoc.engine.PageTextSelection
import app.smallthingz.alldoc.engine.TextBoundary
import app.smallthingz.alldoc.engine.TextBox
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

class NativePageSelectionControllerTest {
    @Test fun endpointActionsRetainOppositeAnchorAndRejectStaleSamePageOwners() = checkedMain {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val source = PageText("ABCD", listOf(TextBox(0, 4, .1f, .2f, .9f, .4f)), glyphs =
            (0..3).map { TextBox(it, it + 1, .1f + it * .2f, .2f, .3f + it * .2f, .4f) })
        var admitted = true
        val interactions = mutableListOf<Boolean>()
        val control = NativePageSelectionController(scope, 42, { admitted && it == 42L }, { source },
            { _, _ -> fail("Cached action must not request text") }, null, {}, {},
            onInteraction = { _, active, _ -> interactions.add(active) })
        try {
            fun select() {
                assertTrue(control.beginWord(0, PointF(.5f, .3f), PointF(), PointF(1f, 1f)))
                assertNull(control.endpointAdjustment(0, NativeReaderSelectionHandle.End, true))
                control.endStationaryWord()
            }
            select()
            val original = requireNotNull(control.selection)
            val oldEnd = requireNotNull(control.endpointAdjustment(0, NativeReaderSelectionHandle.End, true))
            val start = requireNotNull(control.endpointAdjustment(0, NativeReaderSelectionHandle.Start, false))
            assertTrue(start())
            assertEquals("BCD", control.copyText)
            assertSame(original.end, control.selection?.end)
            assertEquals(original.endOffset, control.selection?.endOffset)
            assertFalse("Even an unchanged opposite handle retires the old command", oldEnd())
            assertFalse(start())
            val retained = requireNotNull(control.selection)
            assertTrue(requireNotNull(control.endpointAdjustment(0, NativeReaderSelectionHandle.End, true))())
            assertEquals("BC", control.copyText)
            assertSame(retained.start, control.selection?.start)
            assertEquals(listOf(true), interactions)
            val stale = requireNotNull(control.endpointAdjustment(0, NativeReaderSelectionHandle.End, true))
            select()
            assertFalse("Same page replacement must reject earlier receipt", stale())
            val disabled = requireNotNull(control.endpointAdjustment(0, NativeReaderSelectionHandle.End, true))
            admitted = false
            assertFalse(disabled()); assertNull(control.endpointAdjustment(0, NativeReaderSelectionHandle.End, true))
            admitted = true
            control.setActive(false); assertFalse(disabled())
            control.setActive(true); assertFalse(disabled())
            val closed = requireNotNull(control.endpointAdjustment(0, NativeReaderSelectionHandle.End, true))
            control.close(); assertFalse(closed())
            assertEquals(false, interactions.last())
        } finally { control.close(); scope.cancel() }
    }

    @Test fun endpointActionsKeepMultiPageOrderSeparatorsAndOtherSlices() = checkedMain {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        fun words(text: String, offset: Long? = null) = PageText(text, listOf(
            TextBox(0, 1, .1f, .2f, .25f, .4f), TextBox(2, 3, .7f, .2f, .85f, .4f)), sourceStart = offset)
        val sources = mapOf(0 to words("A B"), 1 to words("C D"))
        val control = NativePageSelectionController(scope, 42, { true }, sources::get,
            { _, _ -> }, null, {}, {})
        try {
            assertTrue(control.beginWord(0, PointF(.8f, .3f), PointF(), PointF(1f, 1f)))
            control.moveTo(1, PointF(.8f, .3f), PointF(1f, 1f), release = true)
            assertEquals("B\nC D", control.copyText)
            val last = requireNotNull(control.rangeOn(1))
            assertNull(control.endpointAdjustment(1, NativeReaderSelectionHandle.Start, true))
            assertTrue(requireNotNull(control.endpointAdjustment(0, NativeReaderSelectionHandle.Start, true))())
            assertEquals(" B\nC D", control.copyText)
            assertEquals("Whitespace endpoint uses the previous word's measured trailing edge",
                .25f, requireNotNull(control.rangeOn(0)).start.x, 0f)
            assertSame(last, control.rangeOn(1))
            assertTrue(requireNotNull(control.endpointAdjustment(0, NativeReaderSelectionHandle.Start, true))())
            assertEquals("A B\nC D", control.copyText)
            val first = requireNotNull(control.rangeOn(0))
            assertTrue(requireNotNull(control.endpointAdjustment(1, NativeReaderSelectionHandle.End, true))())
            assertEquals("A B\nC ", control.copyText)
            assertSame(first, control.rangeOn(0))
            assertTrue(control.multiplePages)
            assertTrue(requireNotNull(control.endpointAdjustment(1, NativeReaderSelectionHandle.End, true))())
            assertEquals("A B\nC", control.copyText)
            assertNull("Do not collapse or silently remove the endpoint page", control.endpointAdjustment(1, NativeReaderSelectionHandle.End, true))
        } finally { control.close(); scope.cancel() }
    }

    @Test fun endpointActionsPreserveContinuousPageWhitespaceWithoutAddingSeparator() = checkedMain {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val sources = mapOf(0 to PageText("A ", listOf(TextBox(0, 1, .1f, .2f, .3f, .4f)), sourceStart = 0L),
            1 to PageText("\n", emptyList(), sourceStart = 2L),
            2 to PageText("B C", listOf(TextBox(0, 1, .1f, .2f, .3f, .4f),
                TextBox(2, 3, .6f, .2f, .8f, .4f)), sourceStart = 3L))
        val control = NativePageSelectionController(scope, 42, { true }, sources::get,
            { _, _ -> }, null, {}, {}, readPage = { _, page -> sources[page] })
        try {
            assertTrue(control.beginWord(0, PointF(.2f, .3f), PointF(), PointF(1f, 1f)))
            control.moveTo(2, PointF(.7f, .3f), PointF(1f, 1f), release = true)
            assertEquals("A \nB C", control.copyText)
            assertTrue(requireNotNull(control.endpointAdjustment(2, NativeReaderSelectionHandle.End, true))())
            assertEquals("A \nB ", control.copyText)
            assertNull(control.rangeOn(1))
        } finally { control.close(); scope.cancel() }
    }

    @Test fun endpointActionsRejectPendingCrossPageAndQueriedGeometry() = checkedMain {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val source = PageText("A B", listOf(TextBox(0, 1, .1f, .2f, .3f, .4f), TextBox(2, 3, .6f, .2f, .8f, .4f)))
        val reply = CompletableDeferred<PageText?>()
        val control = NativePageSelectionController(scope, 42, { true }, { if (it == 0) source else null },
            { _, _ -> }, null, {}, {}, readPage = { _, _ -> reply.await() })
        try {
            assertTrue(control.beginWord(0, PointF(.7f, .3f), PointF(), PointF(1f, 1f)))
            control.endStationaryWord()
            val stale = requireNotNull(control.endpointAdjustment(0, NativeReaderSelectionHandle.Start, true))
            assertTrue(control.beginHandle(NativeReaderSelectionHandle.End, requireNotNull(control.selection).end, PointF(1f, 1f)))
            control.moveTo(1, PointF(.7f, .3f), PointF(1f, 1f), release = true)
            assertFalse(control.endpointActionsReady)
            assertFalse(stale())
            assertNull(control.endpointAdjustment(0, NativeReaderSelectionHandle.Start, true))
            control.clear()
            reply.complete(source)
            assertNull(control.selection)
        } finally { control.close(); scope.cancel() }
        val queried = requireNotNull(nativeQueriedPageSelection(0, PageTextSelection("A", listOf(source.boxes.first()),
            TextBoundary(-1, .1f, .4f), TextBoundary(-1, .3f, .4f))))
        assertNull(nativePageEndpointSelection(queried, NativeReaderSelectionHandle.End, false))
    }

    @Test fun endpointMovementUsesRtlMeasuredCaretAndRetainsFixedDirection() = checkedMain {
        val glyphs = listOf(TextBox(0, 1, .7f, .2f, .9f, .4f, true),
            TextBox(1, 2, .4f, .2f, .6f, .4f, true), TextBox(2, 3, .1f, .2f, .3f, .4f, true))
        val source = PageText("אבג", listOf(TextBox(0, 3, .1f, .2f, .9f, .4f, true)), glyphs = glyphs)
        val initial = requireNotNull(nativePageWordSelection(0, source, PointF(.5f, .3f)))
        val moved = requireNotNull(nativePageEndpointSelection(initial, NativeReaderSelectionHandle.Start, false))
        assertEquals("בג", moved.text)
        assertEquals(.6f, moved.start.x, 0f)
        assertTrue(moved.startRtl)
        assertSame(initial.end, moved.end)
        assertEquals(initial.endRtl, moved.endRtl)
    }

    @Test fun endpointMovementUsesExistingMathCopyInsteadOfSlicingCopiedPunctuation() = checkedMain {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val atoms = listOf(TextBox(0, 1, .1f, .1f, .3f, .2f), TextBox(1, 2, .1f, .3f, .3f, .4f))
        val group = org.json.JSONObject().put("kind", "fraction").put("start", 0).put("split", 1).put("end", 2)
        val structure = app.smallthingz.alldoc.engine.MathSelectionStructure.read(
            org.json.JSONArray().put(group), org.json.JSONArray(), "12", atoms)
        val source = PageText("12", atoms, glyphs = atoms, scope = PageTextScope.RENDERED_LABELS, mathStructure = structure)
        val control = NativePageSelectionController(scope, 42, { true }, { source }, { _, _ -> }, null, {}, {})
        try {
            assertTrue(control.beginWord(0, PointF(.2f, .15f), PointF(), PointF(1f, 1f)))
            control.endStationaryWord()
            assertEquals("1", control.copyText)
            assertTrue(requireNotNull(control.endpointAdjustment(0, NativeReaderSelectionHandle.End, false))())
            assertEquals("1/2", control.copyText)
            assertTrue(requireNotNull(control.endpointAdjustment(0, NativeReaderSelectionHandle.Start, false))())
            assertEquals("2", control.copyText)
        } finally { control.close(); scope.cancel() }
    }

    @Test fun failedPageTextReleasesPendingOwnerAfterFingerUpAndAllowsRetry() = checkedMain {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val interactions = mutableListOf<Boolean>()
        val failures = mutableListOf<() -> Unit>()
        var source: PageText? = null
        lateinit var controller: NativePageSelectionController
        controller = NativePageSelectionController(scope, 42, { it == 42L }, { source },
            { _, page -> failures.add(requireNotNull(controller.pendingPageTextFailure(page))) },
            null, {}, {}, onInteraction = { _, active, _ -> interactions.add(active) })
        try {
            val point = PointF(.3f, .3f)
            val scale = PointF(1f, 1f)
            assertTrue(controller.beginWord(0, point, PointF(), scale))
            controller.endStationaryWord()
            assertEquals(listOf(true), interactions)
            assertNull(controller.copyText)
            failures.single().invoke()
            assertEquals("Failed metadata releases its font-layout owner", listOf(true, false), interactions)
            assertNull(controller.pendingPageTextFailure(0))
            assertNull(controller.selection)
            failures.single().invoke()
            assertEquals("A repeated failure is inert", listOf(true, false), interactions)

            assertTrue(controller.beginWord(0, point, PointF(), scale))
            controller.endStationaryWord()
            source = PageText("retry", listOf(TextBox(0, 5, .2f, .2f, .4f, .4f)))
            controller.pageTextChanged(0)
            assertEquals("retry", controller.copyText)
            failures.last().invoke()
            assertEquals("A completed request no longer owns failure delivery", "retry", controller.copyText)
            assertEquals(listOf(true, false, true), interactions)
        } finally { controller.close(); scope.cancel() }
    }

    @Test fun stalePageTextFailureCannotRetireReplacementOnSamePage() = checkedMain {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val interactions = mutableListOf<Boolean>()
        val failures = mutableListOf<() -> Unit>()
        lateinit var controller: NativePageSelectionController
        controller = NativePageSelectionController(scope, 42, { it == 42L }, { null },
            { _, page -> failures.add(requireNotNull(controller.pendingPageTextFailure(page))) },
            null, {}, {}, onInteraction = { _, active, _ -> interactions.add(active) })
        try {
            val scale = PointF(1f, 1f)
            assertTrue(controller.beginWord(0, PointF(.2f, .3f), PointF(), scale))
            controller.endStationaryWord()
            assertTrue(controller.beginWord(0, PointF(.7f, .3f), PointF(), scale))
            controller.endStationaryWord()
            assertEquals(listOf(true), interactions)
            failures.first().invoke()
            assertNotNull("Old failure must leave the replacement pending", controller.pendingPageTextFailure(0))
            assertEquals("No transient owner release from stale completion", listOf(true), interactions)
            failures.last().invoke()
            assertNull(controller.pendingPageTextFailure(0))
            assertEquals(listOf(true, false), interactions)

            assertTrue(controller.beginWord(0, PointF(.7f, .3f), PointF(), scale))
            // A current failure while the press is still down must retire its drag as well.
            failures.last().invoke()
            assertEquals(listOf(true, false, true, false), interactions)
            assertNull(controller.copyText)
        } finally { controller.close(); scope.cancel() }
    }

    private fun checkedMain(block: () -> Unit) {
        var result: Result<Unit>? = null
        main.runOnMainSync { result = runCatching(block) }
        checkNotNull(result).getOrThrow()
    }

    @Test fun handlesCrossPagesInReadingOrderAndSkipOnlyConfirmedEmptyPages() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try { main.runOnMainSync {
            val scale = PointF(1f, 2f)
            val hit = PointF(.8f, .4f)
            fun words(value: String) = PageText(value, listOf(
                TextBox(0, 1, .1f, .3f, .25f, .5f), TextBox(2, 3, .7f, .3f, .85f, .5f)))
            val pages = mapOf(0 to words("A B"), 2 to words("C D"))
            var middle = PageText("", emptyList(), scope = PageTextScope.WHOLE_PAGE)
            val control = NativePageSelectionController(scope, 42, { it == 42L }, pages::get,
                { _, _ -> }, null, {}, {}, readPage = { _, index -> if (index == 1 || index == 3) middle else null })
            try {
                assertTrue(control.beginWord(0, hit, PointF(), scale))
                var accepted: NativeReaderSelectionHandle? = null
                control.moveTo(2, hit, scale, release = true) { accepted = it }
                assertEquals(NativeReaderSelectionHandle.End, accepted)
                assertEquals("B\nC D", control.copyText)
                assertNull(control.rangeOn(1))
                assertFalse(control.showsHandle(2, start = true))
                assertFalse(control.showsHandle(0, start = false))
                assertTrue(control.beginHandle(NativeReaderSelectionHandle.Start, PointF(.7f, .5f), scale))
                control.moveTo(2, PointF(.15f, .4f), scale, release = true)
                assertEquals("C D", control.copyText)
                control.clear()
                assertTrue(control.beginWord(2, PointF(.15f, .4f), PointF(), scale))
                accepted = null
                control.moveTo(0, hit, scale, release = true) { accepted = it }
                assertEquals(NativeReaderSelectionHandle.Start, accepted)
                assertEquals("B\nC", control.copyText)
                control.clear()
                assertTrue(control.beginWord(0, hit, PointF(), scale))
                control.moveTo(3, hit, scale, release = true)
                assertEquals("B\nC D", control.copyText)
                assertEquals(2, control.selection?.page)
                assertNull(control.rangeOn(3))
                control.clear()
                assertTrue(control.beginWord(2, hit, PointF(), scale))
                control.moveTo(1, hit, scale, release = true)
                assertEquals("C D", control.copyText)
                assertEquals(2, control.selection?.page)
                control.clear()
                middle = middle.copy(complete = false)
                assertTrue(control.beginWord(0, hit, PointF(), scale))
                accepted = null
                control.moveTo(2, hit, scale, release = true) { accepted = it }
                assertNull(accepted)
                assertEquals("B", control.copyText)
            } finally { control.close() }
        } } finally { scope.cancel() }
    }

    @Test fun delayedBackwardWordExtensionRevealsItsAcceptedLogicalStart() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try { main.runOnMainSync {
            var source: PageText? = null
            var side: NativeReaderSelectionHandle? = null
            val control = NativePageSelectionController(scope, 42, { it == 42L }, { source }, { _, _ -> }, null, {}, {})
            val scale = PointF(1f, 1f)
            try {
                assertTrue(control.beginWord(0, PointF(.75f, .4f), PointF(), scale))
                control.moveTo(0, PointF(.2f, .4f), scale, release = true) { side = it }
                assertNull(side)
                source = PageText("one two", listOf(TextBox(0, 3, .1f, .3f, .3f, .5f), TextBox(4, 7, .6f, .3f, .9f, .5f)))
                control.pageTextChanged(0)
                assertEquals("one two", control.copyText)
                assertEquals(NativeReaderSelectionHandle.Start, side)
            } finally { control.close() }
        } } finally { scope.cancel() }
    }

    @Test fun crossPageCopyPreservesContinuousSourceAndSeparatesIndependentPages() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try { main.runOnMainSync {
            val hit = PointF(.5f, .4f)
            val scale = PointF(1f, 2f)
            fun word(value: String, sourceStart: Long?) = PageText(value,
                listOf(TextBox(0, 3, .1f, .3f, .85f, .5f)), sourceStart = sourceStart)
            val pages = mutableMapOf(
                0 to word("abc", 0L),
                1 to word("def\n", 3L),
                2 to PageText(" \n\t", emptyList(), sourceStart = 7L),
                3 to word("ghi", 10L),
            )
            val control = NativePageSelectionController(scope, 42, { it == 42L }, pages::get,
                { _, _ -> }, null, {}, {}, readPage = { _, index -> pages[index] })
            try {
                assertTrue(control.beginWord(0, hit, PointF(), scale))
                control.moveTo(1, hit, scale, release = true)
                assertEquals("abcdef", control.copyText)

                assertTrue(control.beginWord(0, hit, PointF(), scale))
                control.moveTo(3, hit, scale, release = true)
                assertEquals("abcdef\n \n\tghi", control.copyText)
                assertNull(control.rangeOn(2))

                pages[1] = word("def", 3L).copy(complete = false)
                assertTrue(control.beginWord(0, hit, PointF(), scale))
                control.moveTo(3, hit, scale, release = true)
                assertEquals("abc", control.copyText)

                pages[0] = word("abc", null)
                pages[1] = word("def", null)
                assertTrue(control.beginWord(0, hit, PointF(), scale))
                control.moveTo(1, hit, scale, release = true)
                assertEquals("abc\ndef", control.copyText)
            } finally { control.close() }
        } } finally { scope.cancel() }
    }

    @Test fun newWordRetiresCrossPageResultEvenWhenEngineFinishesLate() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val pending = CompletableDeferred<PageTextSelection?>()
        var notified = false
        val first = PageText("one two", listOf(TextBox(0, 3, .1f, .1f, .4f, .3f),
            TextBox(4, 7, .6f, .1f, .9f, .3f)))
        val scale = PointF(1f, 1f)
        lateinit var control: NativePageSelectionController
        try {
            main.runOnMainSync {
                control = NativePageSelectionController(scope, 42L, { it == 42L }, { if (it == 0) first else null },
                    { _, _ -> }, { _, _, _, _ -> withContext(NonCancellable) { pending.await() } }, {}, {})
                assertTrue(control.beginWord(0, PointF(.2f, .2f), PointF(), scale))
                control.moveTo(1, PointF(.5f, .2f), scale, release = true) { notified = true }
                assertNull(control.copyText)
                assertEquals("one", control.rangeOn(0)?.text)
                assertTrue(control.beginWord(0, PointF(.8f, .2f), PointF(), scale))
                pending.complete(PageTextSelection("late", listOf(TextBox(0, 4, .1f, .1f, .5f, .3f)),
                    TextBoundary(0, .1f, .3f), TextBoundary(4, .5f, .3f)))
            }
            main.waitForIdleSync()
            main.runOnMainSync {
                assertEquals("two", control.copyText)
                assertFalse(notified)
                assertNull(control.rangeOn(1))
            }
        } finally { main.runOnMainSync { control.close() }; scope.cancel() }
    }

    @Test fun emptyPageAndWhitespaceMissesStayQuiet() {
        val notices = mutableListOf<String?>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try { main.runOnMainSync {
            val empty = PageText("", emptyList(), scope = PageTextScope.WHOLE_PAGE)
            for (page in listOf(empty, empty.copy(complete = false), empty.copy(text = "ink elsewhere"))) {
                notices.clear()
                val control = NativePageSelectionController(scope, 1, { true }, { page }, { _, _ -> },
                    { _, _, _, _ -> null }, {}, notices::add, readPage = { _, _ -> error("Unexpected page read on a point miss") })
                try {
                    control.beginWord(0, PointF(.9f, .9f), PointF(), PointF(1f, 1f))
                    assertTrue(notices.filterNotNull().isEmpty())
                    assertNull(control.copyText)
                } finally { control.close() }
            }
        } } finally { scope.cancel() }
    }

    @Test fun renderedLabelRequestOwnsOnePendingGesture() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        main.runOnMainSync {
            var first: RenderedLabelRequest? = null
            var second: RenderedLabelRequest? = null
            var published: PageText? = null
            lateinit var controller: NativePageSelectionController
            controller = NativePageSelectionController(scope, 17L, { true }, { published },
                { _, index ->
                    val token = requireNotNull(controller.pendingRenderedLabelRequest(index))
                    if (first == null) first = token else second = token
                }, null, invalidate = {}, notice = {})
            try {
                val point = PointF(.3f, .3f)
                val zero = PointF(0f, 0f)
                val scale = PointF(1f, 1f)
                assertTrue(controller.beginWord(0, point, zero, scale))
                assertTrue(requireNotNull(first).current())
                val stoppedSignal = CancellationSignal()
                val stoppedJob = Job()
                requireNotNull(first).attachCancellation { stoppedSignal.cancel(); stoppedJob.cancel() }
                controller.cancelDrag()
                assertTrue(stoppedSignal.isCanceled)
                assertTrue(stoppedJob.isCancelled)
                assertFalse(requireNotNull(first).current())
                assertTrue(controller.beginWord(0, point, zero, scale))
                requireNotNull(first).unavailable()
                assertTrue(requireNotNull(second).current())
                val acceptedSignal = CancellationSignal()
                val acceptedJob = Job()
                requireNotNull(second).attachCancellation { acceptedSignal.cancel(); acceptedJob.cancel() }
                val box = TextBox(0, 1, .2f, .2f, .4f, .4f)
                published = PageText("A", listOf(box), complete = false, glyphs = listOf(box), scope = PageTextScope.RENDERED_LABELS)
                controller.pageTextChanged(0)
                assertEquals("A", controller.selection?.text)
                assertFalse(requireNotNull(second).current())
                assertFalse(controller.selectAll())
                controller.clear()
                assertFalse(acceptedSignal.isCanceled)
                assertTrue(acceptedJob.isActive)
                acceptedJob.complete()
            } finally { controller.close(); scope.cancel() }
        }
    }

    private val main get() = InstrumentationRegistry.getInstrumentation()

    private fun pointQueryCaches() = listOf(
        PageText("word tail end", emptyList(), scope = PageTextScope.WHOLE_PAGE),
        PageText("elsewhere", listOf(TextBox(0, 9, .02f, .7f, .15f, .8f)), complete = false),
        PageText("word", listOf(TextBox(0, 4, .25f, .1f, .6f, .2f)), complete = false),
    )

    @Test fun partialAndWholePageCachesUsePointSelectionForWordAndHandleDrags() {
        for (cached in pointQueryCaches()) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val requests = mutableListOf<Pair<PointF, PointF>>()
            val notices = mutableListOf<String?>()
            var metadataRequests = 0
            var controller: NativePageSelectionController? = null
            fun result(text: String, right: Float) = PageTextSelection(text,
                listOf(TextBox(0, text.length, .25f, .1f, right, .2f)),
                TextBoundary(0, .25f, .2f), TextBoundary(text.length, right, .2f))
            try {
                main.runOnMainSync {
                    val current = NativePageSelectionController(scope, 17L, { it == 17L }, { cached },
                        { _, _ -> metadataRequests++ }, { id, page, start, end ->
                            assertEquals(17L, id)
                            assertEquals(0, page)
                            requests += PointF(start.x, start.y) to PointF(end.x, end.y)
                            when {
                                start == end -> result("word", .6f)
                                end.x < .9f -> result("word tail", .9f)
                                else -> result("word tail end", .98f)
                            }
                        }, invalidate = {}, notice = { notices += it })
                    controller = current
                    assertTrue(current.beginWord(0, PointF(.5f, .15f), PointF(0f, 0f), PointF(1f, 1f)))
                    assertEquals("The point query owns selection despite existing metadata", 1, requests.size)
                    val word = requireNotNull(current.selection)
                    assertEquals("word", word.text)
                    assertTrue(word.queried)
                    assertNull(word.cachedPage)
                    assertEquals(PointF(.5f, .15f), requests.single().first)
                    assertEquals(PointF(.5f, .15f), requests.single().second)

                    // Continue the original long press beyond the incomplete cached prefix.
                    current.move(PointF(.85f, .15f))
                    assertEquals(2, requests.size)
                    assertEquals(PointF(.25f, .2f), requests.last().first)
                    assertEquals(PointF(.85f, .15f), requests.last().second)
                    assertEquals("word tail", current.selection?.text)
                    current.end(PointF(.85f, .15f))
                    assertEquals("word tail", current.selection?.text)

                    val beforeHandle = requests.size
                    assertTrue(current.beginHandle(NativeReaderSelectionHandle.End,
                        PointF(.91f, .21f), PointF(1f, 1f)))
                    current.move(PointF(.99f, .21f))
                    assertEquals(beforeHandle + 1, requests.size)
                    val (fixed, moved) = requests.last()
                    assertEquals(.25f, fixed.x, .00001f)
                    assertEquals(.2f, fixed.y, .00001f)
                    assertEquals("A queried handle retains its grab offset", .98f, moved.x, .00001f)
                    assertEquals(.2f, moved.y, .00001f)
                    assertEquals("word tail end", current.selection?.text)
                    assertTrue(requireNotNull(current.selection).queried)
                    assertEquals(0, metadataRequests)
                    assertTrue("Successful fallback must not publish a failure notice", notices.filterNotNull().isEmpty())
                }
            } finally { main.runOnMainSync { controller?.close() }; scope.cancel() }
        }
    }

    @Test fun completeCacheHitAvoidsQueryAndNoQueryReadersKeepMeasuredHits() {
        for ((complete, queryAvailable) in listOf(true to true, true to false, false to false)) {
            val source = PageText("word", listOf(TextBox(0, 4, .25f, .1f, .6f, .2f)), complete = complete)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            var queries = 0
            var metadataRequests = 0
            val interactions = mutableListOf<Triple<Any, Boolean, Long>>()
            var controller: NativePageSelectionController? = null
            try {
                main.runOnMainSync {
                    val query: (suspend (Long, Int, PointF, PointF) -> PageTextSelection?)? =
                        if (queryAvailable) ({ _, _, _, _ -> queries++; null }) else null
                    val current = NativePageSelectionController(scope, 18L, { it == 18L }, { source },
                        { _, _ -> metadataRequests++ }, query, invalidate = {}, notice = {},
                        onInteraction = { owner, active, identity -> interactions += Triple(owner, active, identity) })
                    controller = current
                    assertTrue(current.beginWord(0, PointF(.5f, .15f), PointF(0f, 0f), PointF(1f, 1f)))
                    val selected = requireNotNull(current.selection)
                    assertEquals("word", selected.text)
                    assertSame(source, selected.cachedPage)
                    assertFalse(selected.queried)
                    assertEquals("A complete measured hit needs no point query", 0, queries)
                    assertEquals(0, metadataRequests)
                    assertEquals(listOf(true), interactions.map { it.second })
                    val interactionOwner = interactions.single().first
                    assertEquals(18L, interactions.single().third)

                    current.end(PointF(.5f, .15f))
                    assertEquals("UP leaves the selected word held", "word", current.selection?.text)
                    current.setActive(false)
                    assertEquals("An inactive surface still owns its held selection", "word", current.selection?.text)
                    assertEquals(listOf(true), interactions.map { it.second })
                    current.setActive(true)
                    assertTrue(current.beginWord(0, PointF(.5f, .15f), PointF(0f, 0f), PointF(1f, 1f)))
                    assertEquals("Replacing a held range must not release its owner", listOf(true), interactions.map { it.second })
                    current.close()
                    current.close()
                    assertNull(current.selection)
                    assertEquals(listOf(true, false), interactions.map { it.second })
                    interactions.forEach { (owner, _, identity) ->
                        assertSame(interactionOwner, owner)
                        assertEquals(18L, identity)
                    }
                }
            } finally { main.runOnMainSync { controller?.close() }; scope.cancel() }
        }
    }

    @Test fun cachedGeometryMissWithoutPointQueryDoesNotFabricateSelectionOrRequests() {
        for (cached in pointQueryCaches()) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            var metadataRequests = 0
            var controller: NativePageSelectionController? = null
            try {
                main.runOnMainSync {
                    val current = NativePageSelectionController(scope, 19L, { it == 19L }, { cached },
                        { _, _ -> metadataRequests++ }, null, invalidate = {}, notice = {})
                    controller = current
                    assertTrue(current.beginWord(0, PointF(.5f, .5f), PointF(0f, 0f), PointF(1f, 1f)))
                    assertNull(current.selection)
                    assertEquals(0, metadataRequests)
                }
            } finally { main.runOnMainSync { controller?.close() }; scope.cancel() }
        }
    }

    private fun touchingLineContext(prior: TextBox = TextBox(0, 5, .1f, .03f, .4f, .09f), bodyTop: Float = .3f): PageSelectionContext {
        val bodyBottom = bodyTop + .1f
        val words = listOf(prior,
            TextBox(6, 11, .1f, .1f, .4f, .3f),
            TextBox(12, 16, .1f, bodyTop, .26f, bodyBottom),
            TextBox(17, 21, .3f, bodyTop, .46f, bodyBottom))
        val glyphs = words.flatMap { word ->
            val step = (word.right - word.left) / (word.end - word.start)
            (word.start until word.end).map { index ->
                word.copy(start = index, end = index + 1, left = word.left + (index - word.start) * step,
                    right = word.left + (index - word.start + 1) * step)
            }
        }
        val page = PageText("Prior\nTitle\nBody tail", words, glyphs = glyphs)
        return requireNotNull(PageSelectionContext.fromPage(page, 612f, 792f))
    }

    @Test fun queriedFixedBoundariesSurviveAnEmptyPageAndRegrabInBothDirections() = checkedMain {
        val origin = touchingLineContext()
        val press = PointF(.25f, .2f)
        val title = requireNotNull(origin.selection(press.x, press.y, press.x, press.y))
        val painted = requireNotNull(origin.selection(title.start.x, title.start.y, 1f, 1f))
        assertEquals(12, painted.start.index)
        assertEquals("Body tail", painted.text)
        val fixedStart = PointF(.1f, .2f)
        assertEquals(6, requireNotNull(origin.selection(fixedStart.x, fixedStart.y, 1f, 1f)).start.index)

        // The next RTL line touches the painted end of bet. Its center is nearer at the seam.
        val glyphs = listOf(TextBox(0, 1, .625f, .125f, .75f, .375f),
            TextBox(1, 2, .5f, .125f, .625f, .375f), TextBox(3, 4, .5f, .375f, .5625f, .4375f),
            TextBox(4, 5, .4375f, .375f, .5f, .4375f))
        val rtl = requireNotNull(PageSelectionContext.fromPage(PageText("אב גד", glyphs, glyphs = glyphs), 612f, 792f))
        val rtlStart = PointF(.75f, .25f)
        val pointer = PointF(.51f, .25f)
        val scale = PointF(1f, 1.3f)
        val requests = mutableListOf<Triple<Int, PointF, PointF>>()
        val middle = Triple(1, PointF(), PointF(1f, 1f))
        val reads = mutableListOf<Pair<Int, Int>>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val control = NativePageSelectionController(scope, 42, { it == 42L }, { null }, { _, _ -> }, { _, page, start, end ->
            requests += Triple(page, start, end)
            when (page) {
                0 -> origin.selection(start.x, start.y, end.x, end.y)
                1 -> null
                2 -> {
                    // A backend logical page-start sentinel denotes the leading edge, on the right here.
                    val first = if (start == PointF()) rtlStart else start
                    rtl.selection(first.x, first.y, end.x, end.y)
                }
                else -> error("Unexpected page $page")
            }
        }, {}, {}, readPage = { _, page ->
            reads += page to requests.size
            PageText("", emptyList(), scope = PageTextScope.WHOLE_PAGE)
        })
        try {
            for (regrab in listOf(false, true)) {
                assertTrue(control.beginWord(0, press, PointF(), scale))
                val word = requireNotNull(control.selection)
                assertEquals("Title", word.text)
                assertEquals(PointF(.1f, .3f), word.start)
                if (regrab) {
                    control.endStationaryWord()
                    assertTrue(control.beginHandle(NativeReaderSelectionHandle.End, word.end, scale))
                }
                requests.clear()
                reads.clear()
                var side: NativeReaderSelectionHandle? = null
                control.moveTo(2, pointer, scale, release = true) { side = it }
                assertEquals(listOf(Triple(0, fixedStart, PointF(1f, 1f)), middle, Triple(2, PointF(), pointer)), requests)
                assertEquals("Read page 1 after its query miss", listOf(1 to 2), reads)
                assertEquals(NativeReaderSelectionHandle.End, side)
                assertEquals("Title\nBody tail\nאב", control.copyText)
                val first = requireNotNull(control.rangeOn(0))
                assertEquals(6, first.startOffset)
                assertEquals(word.start, first.start)
                assertNull(control.rangeOn(1))
                assertTrue(control.showsHandle(0, true))
                assertFalse(control.showsHandle(0, false))
                assertFalse(control.showsHandle(2, true))
                assertTrue(control.showsHandle(2, false))
                val last = requireNotNull(control.rangeOn(2))
                assertEquals("אב", last.text)
                assertEquals(2, last.endOffset)
                assertTrue(last.startRtl && last.endRtl)
                assertEquals(.75f, last.start.x, 0f)
                assertEquals(PointF(.5f, .375f), last.end)
                assertEquals(.25f, last.endQueryY, 0f)
            }
            val start = requireNotNull(control.rangeOn(0)).start
            assertTrue(control.beginHandle(NativeReaderSelectionHandle.Start, start, scale))
            control.moveTo(0, PointF(.101f, .35f), scale, release = true)
            assertEquals(Triple(2, PointF(), PointF(.5f, .25f)), requests.last())
            assertEquals("Body tail\nאב", control.copyText)

            // Same-page grip moves use the drag anchor instead of the cross-page fixed point.
            assertTrue(control.beginWord(0, press, PointF(), scale))
            control.endStationaryWord()
            val word = requireNotNull(control.selection)
            assertTrue(control.beginHandle(NativeReaderSelectionHandle.Start, word.start, scale))
            control.moveTo(0, PointF(.101f, .06f), scale, release = true)
            assertEquals(PointF(word.end.x, .2f), requests.last().third)
            assertEquals("Prior\nTitle", control.copyText)
        } finally { control.close(); scope.cancel() }
    }

    @Test fun queriedMiddleMissRequiresCompleteBlankMetadataFromTheCurrentOwner() = checkedMain {
        val origin = touchingLineContext()
        val blank = PageText("", emptyList(), scope = PageTextScope.WHOLE_PAGE)
        val scale = PointF(1f, 1.3f)
        val press = PointF(.25f, .2f)
        val requests = mutableListOf<Int>()
        val reads = mutableListOf<Int>()
        val delayed = CompletableDeferred<PageText>()
        var metadata: PageText? = blank
        var returnedAfterCancellation = false
        var released = false
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val control = NativePageSelectionController(scope, 42, { it == 42L }, { null }, { _, _ -> }, { _, page, start, end ->
            requests += page
            if (page == 0) origin.selection(start.x, start.y, end.x, end.y) else null
        }, {}, {}, readPage = { _, page ->
            reads += page
            metadata ?: withContext(NonCancellable) { delayed.await() }.also { returnedAfterCancellation = true }
        })
        try {
            fun extend() {
                requests.clear()
                reads.clear()
                assertTrue(control.beginWord(0, press, PointF(), scale))
                control.moveTo(2, PointF(.51f, .25f), scale, release = true) { released = true }
                assertEquals(listOf(0, 0, 1), requests)
                assertEquals(listOf(1), reads)
            }
            for (unconfirmed in listOf(blank.copy(complete = false), blank.copy(text = "unmeasured"))) {
                metadata = unconfirmed
                extend()
                assertEquals("Title", control.copyText)
                assertNull(control.rangeOn(1))
                assertNull(control.rangeOn(2))
                assertFalse(released)
            }
            metadata = null
            extend()
            assertNull(control.copyText)
            assertTrue(control.beginWord(0, PointF(.12f, .06f), PointF(), scale))
            control.endStationaryWord()
            assertEquals("Prior", control.copyText)
            delayed.complete(blank)
            assertTrue(returnedAfterCancellation)
            assertEquals(listOf(0, 0, 1, 0), requests)
            assertEquals("Prior", control.copyText)
            assertNull(control.rangeOn(1))
            assertNull(control.rangeOn(2))
            assertFalse(released)
        } finally { control.close(); delayed.complete(blank); scope.cancel() }
    }

    @Test fun queriedWordDragKeepsTheHeldWordAcrossTouchingLineBands() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val firstWordReady = CompletableDeferred<Unit>()
        val press = PointF(.25f, .2f)
        val bodyEnd = PointF(.259f, .35f)
        val priorStart = PointF(.101f, .06f)
        val scale = PointF(1f, 1.3f)
        var measured = touchingLineContext()
        val overlap = touchingLineContext(TextBox(0, 5, .1f, .15f, .175f, .25f), .31f)
        val overlapEnd = PointF(.259f, .36f)
        val edgeRange = requireNotNull(overlap.selection(.1f, .3f, overlapEnd.x, overlapEnd.y))
        val centerRange = requireNotNull(overlap.selection(.1f, .2f, overlapEnd.x, overlapEnd.y))
        assertEquals(6, edgeRange.start.index)
        assertEquals(0, centerRange.start.index)
        val noSafeAlternative = touchingLineContext(TextBox(0, 5, .1f, .1f, .175f, .3f), .31f)
        val obscuredWord = requireNotNull(noSafeAlternative.selection(press.x, press.y, press.x, press.y))
        assertEquals("Title", obscuredWord.text)
        assertEquals("An interior that resolves to a different word must be rejected",
            obscuredWord.start.y, obscuredWord.start.queryY, 0f)
        // Both glyphs contain the displayed caret at the shared edge. The lower glyph
        // has the closer center, so a point-only round trip starts at Body.
        val seam = requireNotNull(measured.selection(.1f, .3f, bodyEnd.x, bodyEnd.y))
        assertEquals("Body", seam.text)
        assertEquals(12, seam.start.index)
        var controller: NativePageSelectionController? = null
        try {
            main.runOnMainSync {
                val current = NativePageSelectionController(scope, 44L, { it == 44L }, { null },
                    { _, _ -> fail("The query route must not depend on published text metadata") },
                    { _, _, start, end ->
                        if (start == end) firstWordReady.await()
                        measured.selection(start.x, start.y, end.x, end.y)
                    }, {}, {})
                controller = current
                assertTrue(current.beginWord(0, press, PointF(), scale))
                assertNull(current.selection)
                // Queue the drag before the first query publishes its word.
                current.move(bodyEnd)
                firstWordReady.complete(Unit)
            }
            main.waitForIdleSync()
            main.runOnMainSync {
                val current = requireNotNull(controller)
                assertEquals("Title\nBody", current.copyText)
                val forward = requireNotNull(current.selection)
                assertTrue(forward.queried)
                assertEquals(6, forward.startOffset)
                assertEquals(16, forward.endOffset)
                assertEquals(PointF(.1f, .3f), forward.start)
                current.end(bodyEnd)

                assertTrue(current.beginWord(0, press, PointF(), scale))
                assertEquals("Title", current.copyText)
                current.moveTo(0, priorStart, scale, release = true)
                assertEquals("Prior\nTitle", current.copyText)
                val reverse = requireNotNull(current.selection)
                assertEquals(0, reverse.startOffset)
                assertEquals(11, reverse.endOffset)
                assertEquals(.3f, reverse.end.y, 0f)

                // This overlapping line would win at the midpoint. The valid edge
                // must stay the query point instead of widening Copy to include Prior.
                measured = overlap
                assertTrue(current.beginWord(0, press, PointF(), scale))
                assertEquals("Title", current.copyText)
                current.moveTo(0, overlapEnd, scale, release = true)
                assertEquals("Title\nBody", current.copyText)
                val overlappingRange = requireNotNull(current.selection)
                assertEquals(6, overlappingRange.startOffset)
                assertEquals(16, overlappingRange.endOffset)
                assertEquals(PointF(.1f, .3f), overlappingRange.start)
            }
        } finally {
            firstWordReady.complete(Unit)
            main.runOnMainSync { controller?.close() }
            scope.cancel()
        }
    }

    @Test fun cachedWordDragStillCrossesMeasuredLinesAfterOptionalLayoutEviction() = checkedMain {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        fun glyphs(start: Int, count: Int, left: Float, top: Float) = (0 until count).map { i ->
            TextBox(start + i, start + i + 1, left + i * .06f, top, left + (i + 1) * .06f, top + .1f)
        }
        val source = PageText("Title\nBody tail", listOf(
            TextBox(0, 5, .1f, .1f, .4f, .2f),
            TextBox(6, 10, .1f, .4f, .34f, .5f),
            TextBox(11, 15, .4f, .4f, .64f, .5f)),
            glyphs = glyphs(0, 5, .1f, .1f) + glyphs(6, 4, .1f, .4f) + glyphs(11, 4, .4f, .4f))
        var published: PageText? = source
        val control = NativePageSelectionController(scope, 42, { it == 42L }, { published },
            { _, _ -> fail("The held word already owns measured layout") },
            { _, _, _, _ -> error("The cached drag must not switch to a point query") }, {}, {})
        try {
            val scale = PointF(947f, 533f)
            assertTrue(control.beginWord(0, PointF(.25f, .15f), PointF(), scale))
            assertEquals("Title", control.copyText)
            published = null
            val endpoint = PointF(.335f, .45f)
            control.moveTo(0, endpoint, scale, release = false)
            control.moveTo(0, endpoint, scale, release = true)
            assertEquals("Title\nBody", control.copyText)
            val range = requireNotNull(control.rangeOn(0))
            assertEquals(0, range.startOffset)
            assertEquals(10, range.endOffset)
            assertSame(source, range.cachedPage)
            control.clearIfGeometryChanged { it == 0 }
            assertNull(control.rangeOn(0))
            assertNull(control.copyText)
        } finally { control.close(); scope.cancel() }
    }

    @Test fun delayedGeometryRetainsWordAndExtendsToTheReleasedPoint() {
        val source = PageText("large small tail", listOf(
            TextBox(0, 5, .1f, .1f, .8f, .5f), TextBox(6, 11, .3f, .2f, .4f, .3f),
            TextBox(12, 16, .82f, .2f, .9f, .3f)))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var cached: PageText? = null
        var requested = -1
        val interactions = mutableListOf<Triple<Any, Boolean, Long>>()
        lateinit var controller: NativePageSelectionController
        try {
            main.runOnMainSync {
                controller = NativePageSelectionController(scope, 754L, { it == 754L }, { cached },
                    { identity, page ->
                        assertEquals(754L, identity)
                        assertEquals("The geometry request starts inside its interaction", listOf(true), interactions.map { it.second })
                        requested = page
                    }, null, {}, {},
                    onInteraction = { owner, active, identity -> interactions += Triple(owner, active, identity) })
                assertTrue(controller.beginWord(0, PointF(.35f, .25f), PointF(0f, 0f), PointF(400f, 160f)))
                assertEquals(0, requested)
                controller.move(PointF(.85f, .25f))
                controller.end(PointF(.85f, .25f))
                assertNull(controller.selection)
                assertEquals("Released input still owns the outstanding geometry", listOf(true), interactions.map { it.second })
                cached = source
                controller.pageTextChanged(0)
                assertEquals("small tail", controller.selection?.text)
                assertEquals(.3f, requireNotNull(controller.selection).start.x, 0f)
                assertEquals(.9f, requireNotNull(controller.selection).end.x, 0f)
                assertEquals(listOf(true), interactions.map { it.second })
                val interactionOwner = interactions.single().first
                controller.clear()
                controller.clear()
                assertNull(controller.selection)
                assertEquals(listOf(true, false), interactions.map { it.second })
                interactions.forEach { (owner, _, identity) ->
                    assertSame(interactionOwner, owner)
                    assertEquals(754L, identity)
                }
            }
        } finally { main.runOnMainSync { controller.close() }; scope.cancel() }
    }

    @Test fun cancelledOlderQueryCannotReplaceNewerSelection() {
        for (cached in listOf<PageText?>(null) + pointQueryCaches()) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val first = CompletableDeferred<PageTextSelection?>()
            val second = CompletableDeferred<PageTextSelection?>()
            lateinit var controller: NativePageSelectionController
            var calls = 0
            val interactions = mutableListOf<Triple<Any, Boolean, Long>>()
            fun result(text: String, left: Float, right: Float) = PageTextSelection(text,
                listOf(TextBox(0, text.length, left, .1f, right, .2f)),
                TextBoundary(0, left, .2f), TextBoundary(text.length, right, .2f))
            try {
                main.runOnMainSync {
                    controller = NativePageSelectionController(scope, 1L, { it == 1L }, { cached }, { _, _ -> },
                        { _, _, start, _ ->
                            calls++
                            // Let the retired request really finish after its replacement starts.
                            if (start.x < .5f) withContext(NonCancellable) { first.await() } else second.await()
                        }, {}, {},
                        onInteraction = { owner, active, identity -> interactions += Triple(owner, active, identity) })
                    assertTrue(controller.beginWord(0, PointF(.35f, .15f), PointF(0f, 0f), PointF(1f, 1f)))
                    assertTrue(controller.beginWord(0, PointF(.8f, .15f), PointF(0f, 0f), PointF(1f, 1f)))
                    assertEquals("Both explicit requests must reach the point query", 2, calls)
                    assertEquals("Replacing pending work must not release its owner", listOf(true), interactions.map { it.second })
                    first.complete(result("old", .1f, .3f))
                }
                main.waitForIdleSync()
                main.runOnMainSync {
                    assertNull("The replacement is still pending", controller.selection)
                    assertEquals("The retired query must not release the replacement", listOf(true), interactions.map { it.second })
                    second.complete(result("new", .7f, .9f))
                }
                main.waitForIdleSync()
                main.runOnMainSync {
                    assertEquals("new", controller.selection?.text)
                    assertEquals(listOf(true), interactions.map { it.second })
                    val interactionOwner = interactions.single().first
                    controller.close()
                    controller.close()
                    assertNull(controller.selection)
                    assertEquals(listOf(true, false), interactions.map { it.second })
                    interactions.forEach { (owner, _, identity) ->
                        assertSame(interactionOwner, owner)
                        assertEquals(1L, identity)
                    }
                }
            } finally {
                try {
                    main.runOnMainSync {
                        first.complete(null)
                        second.complete(null)
                        controller.close()
                    }
                } finally { scope.cancel() }
            }
        }
    }

    @Test fun backgroundingCancelsPendingQueryAndAllowsFreshSelectionOnResume() {
        for (cached in listOf<PageText?>(null) + pointQueryCaches()) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val pending = CompletableDeferred<PageTextSelection?>()
            val fresh = CompletableDeferred<PageTextSelection?>()
            var call = 0
            lateinit var controller: NativePageSelectionController
            fun result(text: String) = PageTextSelection(text,
                listOf(TextBox(0, text.length, .1f, .1f, .5f, .2f)),
                TextBoundary(0, .1f, .2f), TextBoundary(text.length, .5f, .2f))
            try {
                main.runOnMainSync {
                    controller = NativePageSelectionController(scope, 1L, { it == 1L }, { cached }, { _, _ -> },
                        { _, _, _, _ -> if (call++ == 0) pending.await() else fresh.await() }, {}, {})
                    assertTrue(controller.beginWord(0, PointF(.35f, .15f), PointF(0f, 0f), PointF(1f, 1f)))
                    assertEquals(1, call)
                    controller.setActive(false)
                    pending.complete(result("old"))
                    assertNull(controller.selection)
                    assertFalse(controller.beginWord(0, PointF(.35f, .15f), PointF(0f, 0f), PointF(1f, 1f)))
                    controller.setActive(true)
                    assertTrue(controller.beginWord(0, PointF(.35f, .15f), PointF(0f, 0f), PointF(1f, 1f)))
                    assertEquals(2, call)
                    fresh.complete(result("new"))
                }
                main.waitForIdleSync()
                main.runOnMainSync { assertEquals("new", controller.selection?.text) }
            } finally { main.runOnMainSync { controller.close() }; scope.cancel() }
        }
    }

    @Test fun queriedHandleDragKeepsItsGrabOffsetAndFixedEndpointAtPageEdge() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val requests = ArrayList<Pair<PointF, PointF>>()
        lateinit var controller: NativePageSelectionController
        try {
            main.runOnMainSync {
                controller = NativePageSelectionController(scope, 1L, { it == 1L }, { null }, { _, _ -> },
                    { identity, page, start, end ->
                        assertEquals(1L, identity)
                        assertEquals(2, page)
                        requests.add(PointF(start.x, start.y) to PointF(end.x, end.y))
                        require(end.x in 0f..1f && end.y in 0f..1f)
                        if (end == PointF(1f, 1f)) PageTextSelection("word edge",
                            listOf(TextBox(0, 9, .25f, .1f, .95f, .2f)),
                            TextBoundary(0, .25f, .2f), TextBoundary(9, .95f, .2f))
                        else PageTextSelection("word", listOf(TextBox(0, 4, .25f, .1f, .75f, .2f)),
                            TextBoundary(0, .25f, .2f), TextBoundary(4, .75f, .2f))
                    }, {}, {})
                val origin = PointF(.5f, .15f)
                val outside = PointF(1.2f, 1.3f)
                assertTrue(controller.beginWord(2, origin, PointF(0f, 0f), PointF(1f, 1f)))
                val word = requireNotNull(controller.selection)
                assertEquals(origin to origin, requests.single())

                controller.move(outside)
                assertEquals(word.start to PointF(1f, 1f), requests.last())
                assertEquals("word edge", controller.selection?.text)
                controller.end(origin)
                assertEquals(word, controller.selection)

                assertTrue(controller.beginHandle(NativeReaderSelectionHandle.End, PointF(.76f, .21f), PointF(1f, 1f)))
                controller.move(PointF(.86f, .21f))
                val (fixed, moved) = requests.last()
                assertEquals(.25f, fixed.x, .00001f)
                assertEquals(.2f, fixed.y, .00001f)
                assertEquals(.85f, moved.x, .00001f)
                assertEquals(.2f, moved.y, .00001f)

                val beforeInvalidMove = requests.size
                controller.move(PointF(Float.NaN, .21f))
                controller.move(PointF(.86f, Float.POSITIVE_INFINITY))
                assertEquals(beforeInvalidMove, requests.size)

                controller.end(outside)
                assertEquals(beforeInvalidMove + 1, requests.size)
                assertEquals(fixed to PointF(1f, 1f), requests.last())
                assertEquals("word edge", controller.selection?.text)
                assertEquals(2, requireNotNull(controller.selection).page)
            }
        } finally { main.runOnMainSync { controller.close() }; scope.cancel() }
    }

    @Test fun queriedHandlesExtendShrinkAndRegrabAcrossDeferredMovesAndDistinctReleases() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val extension = CompletableDeferred<Unit>()
        val shrink = CompletableDeferred<Unit>()
        val retired = CompletableDeferred<Unit>()
        val replacement = CompletableDeferred<Unit>()
        val requests = mutableListOf<Pair<PointF, PointF>>()
        val releases = mutableListOf<String>()
        val scale = PointF(600f, 800f)
        lateinit var controller: NativePageSelectionController
        fun result(text: String, right: Float) = PageTextSelection(text,
            listOf(TextBox(0, text.length, .125f, .125f, right, .25f)),
            TextBoundary(0, .125f, .25f), TextBoundary(text.length, right, .25f))
        fun assertRange(text: String, right: Float) {
            val selected = requireNotNull(controller.selection)
            assertTrue(selected.queried)
            assertEquals(text, selected.text)
            assertEquals(PointF(.125f, .25f), selected.start)
            assertEquals(PointF(right, .25f), selected.end)
            assertEquals(0, selected.startOffset)
            assertEquals(text.length, selected.endOffset)
        }
        fun assertReleased(text: String, right: Float) {
            assertRange(text, right)
            assertTrue(controller.canCopy)
            assertEquals(text, controller.copyText)
        }
        fun release(x: Float, label: String) {
            controller.moveTo(0, PointF(x, .28125f), scale, release = true) { side ->
                assertEquals(NativeReaderSelectionHandle.End, side)
                releases += label
            }
        }
        try {
            main.runOnMainSync {
                controller = NativePageSelectionController(scope, 91L, { it == 91L }, { null },
                    { _, _ -> fail("Queried selection must not request cached page geometry") },
                    { identity, page, start, end ->
                        assertEquals(91L, identity)
                        assertEquals(0, page)
                        requests += PointF(start.x, start.y) to PointF(end.x, end.y)
                        val call = requests.size
                        if (call == 1) {
                            assertEquals(PointF(.25f, .1875f) to PointF(.25f, .1875f), requests.last())
                            result("alpha", .375f)
                        } else {
                            // Explicit page-space samples: each grab is 1/32 beyond its accepted tip.
                            val expectedEnd = when (call) {
                                2, 5 -> .625f
                                3, 6 -> .875f
                                4, 8 -> .375f
                                7 -> .5f
                                else -> error("Unexpected selection query $call")
                            }
                            assertEquals(PointF(.125f, .25f) to PointF(expectedEnd, .25f), requests.last())
                            val gate = when (call) {
                                2 -> extension
                                4 -> shrink
                                6 -> retired
                                7 -> replacement
                                else -> null
                            }
                            // Also let a cancelled engine request finish, proving late results cannot publish.
                            if (gate != null) withContext(NonCancellable) { gate.await() }
                            when (call) {
                                2, 5, 7 -> result("alpha beta", .625f)
                                3, 6 -> result("alpha beta gamma", .875f)
                                else -> result("alpha", .375f)
                            }
                        }
                    }, {}, {})
                assertTrue(controller.beginWord(0, PointF(.25f, .1875f), PointF(), scale))
                controller.endStationaryWord()
                assertReleased("alpha", .375f)

                assertTrue(controller.beginHandle(NativeReaderSelectionHandle.End, PointF(.40625f, .28125f), scale))
                controller.moveTo(0, PointF(.65625f, .28125f), scale, release = false)
                release(.90625f, "extended")
                assertEquals(2, requests.size)
                assertRange("alpha", .375f)
                assertNull(controller.copyText)
                assertTrue(releases.isEmpty())
                extension.complete(Unit)
            }
            main.waitForIdleSync()
            main.runOnMainSync {
                assertEquals(3, requests.size)
                assertReleased("alpha beta gamma", .875f)
                assertEquals(listOf("extended"), releases)

                assertTrue(controller.beginHandle(NativeReaderSelectionHandle.End, PointF(.90625f, .28125f), scale))
                controller.moveTo(0, PointF(.40625f, .28125f), scale, release = false)
                release(.65625f, "shrunk")
                assertEquals(4, requests.size)
                assertRange("alpha beta gamma", .875f)
                assertNull(controller.copyText)
                shrink.complete(Unit)
            }
            main.waitForIdleSync()
            main.runOnMainSync {
                assertEquals(5, requests.size)
                assertReleased("alpha beta", .625f)
                assertEquals(listOf("extended", "shrunk"), releases)

                assertTrue(controller.beginHandle(NativeReaderSelectionHandle.End, PointF(.65625f, .28125f), scale))
                controller.moveTo(0, PointF(.90625f, .28125f), scale, release = false)
                release(.40625f, "retired")
                assertEquals(6, requests.size)
                assertRange("alpha beta", .625f)
                assertNull(controller.copyText)

                // Regrab the still-visible accepted tip before either old MOVE or queued UP resolves.
                assertTrue(controller.beginHandle(NativeReaderSelectionHandle.End, PointF(.65625f, .28125f), scale))
                controller.moveTo(0, PointF(.53125f, .28125f), scale, release = false)
                release(.40625f, "regrabbed")
                assertEquals(7, requests.size)
                retired.complete(Unit)
            }
            main.waitForIdleSync()
            main.runOnMainSync {
                assertEquals("Retired work must not replay its queued release", 7, requests.size)
                assertRange("alpha beta", .625f)
                assertFalse(controller.canCopy)
                assertNull(controller.copyText)
                assertEquals(listOf("extended", "shrunk"), releases)
                replacement.complete(Unit)
            }
            main.waitForIdleSync()
            main.runOnMainSync {
                assertEquals(8, requests.size)
                assertReleased("alpha", .375f)
                assertEquals(listOf("extended", "shrunk", "regrabbed"), releases)
            }
        } finally {
            main.runOnMainSync {
                controller.close()
                listOf(extension, shrink, retired, replacement).forEach { it.complete(Unit) }
            }
            scope.cancel()
        }
    }

    @Test fun croppedQueriedHandleDragPreservesHiddenEndpointAndGrabOffset() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val requests = ArrayList<Pair<PointF, PointF>>()
        lateinit var controller: NativePageSelectionController
        try {
            main.runOnMainSync {
                controller = NativePageSelectionController(scope, 1L, { it == 1L }, { null }, { _, _ -> },
                    { _, _, start, end ->
                        requests.add(PointF(start.x, start.y) to PointF(end.x, end.y))
                        PageTextSelection("word", listOf(TextBox(0, 4, .1f, .1f, .75f, .2f)),
                            TextBoundary(0, .1f, .2f, isRtl = true), TextBoundary(4, .75f, .2f, isRtl = false))
                    }, {}, {})
                controller.beginWord(0, PointF(.4f, .15f), PointF(0f, 0f), PointF(1f, 1f))
                controller.end(PointF(.4f, .15f))
                val selected = requireNotNull(controller.selection)
                assertTrue(selected.startRtl)
                assertFalse(selected.endRtl)
                val display = requireNotNull(nativePageSelectionDisplayAnchor(selected, selected.start,
                    RectF(200f, 0f, 800f, 1000f), 1000, 1000))
                assertEquals(200f, display.x, 0f)
                val grabbed = PointF(display.x / 1000f + .006f, display.y / 1000f + .008f)
                assertTrue(controller.beginHandle(NativeReaderSelectionHandle.Start, grabbed, PointF(1f, 1f)))
                controller.move(PointF(grabbed.x + .1f, grabbed.y))
                val (moved, fixed) = requests.last()
                assertEquals(.2f, moved.x, .00001f)
                assertEquals(.2f, moved.y, .00001f)
                assertEquals(.75f, fixed.x, .00001f)
                assertEquals(.2f, fixed.y, .00001f)

                // The finger is still inside the page, but the retained grab offset crosses its edge.
                controller.end(PointF(.05f, grabbed.y))
                assertEquals(0f, requests.last().first.x, 0f)
                assertEquals(.2f, requests.last().first.y, .00001f)
                assertEquals(fixed, requests.last().second)
            }
        } finally { main.runOnMainSync { controller.close() }; scope.cancel() }
    }

    @Test fun renderedLabelSelectionProjectionKeepsLegacyPixelsAcrossPageTransforms() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var controller: NativePageSelectionController? = null
        try {
            main.runOnMainSync {
                val current = NativePageSelectionController(scope, 1L, { it == 1L }, { null }, { _, _ -> },
                    { _, _, _, _ -> PageTextSelection("first second", listOf(
                        TextBox(0, 5, .13f, .17f, .42f, .28f),
                        TextBox(6, 12, .53f, .31f, .91f, .47f)),
                        TextBoundary(0, .13f, .28f), TextBoundary(12, .91f, .47f)) }, {}, {})
                controller = current
                assertTrue(current.beginWord(0, PointF(.2f, .2f), PointF(0f, 0f), PointF(1f, 1f)))
                val selected = requireNotNull(current.selection)
                assertEquals(2, selected.boxes.size)
                val originalBoxes = selected.boxes.map { listOf(it.left, it.top, it.right, it.bottom) }
                val paint = Paint().apply { color = 0x553f51b5 }
                val source = RectF(.07f, -.3f, .94f, .87f)
                for (fullHeight in listOf(.625f, 1.4142135f, -1.25f, 0f, Float.NaN, Float.POSITIVE_INFINITY)) {
                    for (rotation in 0..3) {
                        val expected = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
                        val actual = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
                        try {
                            fun canvas(bitmap: Bitmap) = Canvas(bitmap).apply {
                                drawColor(Color.WHITE)
                                translate(64f, 64f)
                                rotate(rotation * 90f)
                                scale(83.25f, 83.25f)
                                translate(-.5f, -.45f)
                                clipRect(source)
                            }
                            val legacy = canvas(expected)
                            for (box in selected.boxes) {
                                val mapped = RectF(box.left, box.top * fullHeight, box.right, box.bottom * fullHeight)
                                if (mapped.left.isFinite() && mapped.top.isFinite() && mapped.right.isFinite() && mapped.bottom.isFinite())
                                    legacy.drawRect(mapped, paint)
                            }
                            current.draw(canvas(actual), 0, fullHeight, paint, renderedLabels = true)
                            assertTrue("height=$fullHeight rotation=$rotation", expected.sameAs(actual))
                            actual.eraseColor(Color.WHITE)
                            current.draw(Canvas(actual), 1, fullHeight, paint, renderedLabels = true)
                            val pixels = IntArray(128 * 128)
                            actual.getPixels(pixels, 0, 128, 0, 0, 128, 128)
                            assertTrue(pixels.all { it == Color.WHITE })
                        } finally { expected.recycle(); actual.recycle() }
                    }
                }
                assertEquals(originalBoxes, selected.boxes.map { listOf(it.left, it.top, it.right, it.bottom) })
            }
        } finally { main.runOnMainSync { controller?.close() }; scope.cancel() }
    }

}
