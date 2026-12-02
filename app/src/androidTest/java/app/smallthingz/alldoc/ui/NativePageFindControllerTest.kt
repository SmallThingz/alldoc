package app.smallthingz.alldoc.ui

import android.net.Uri
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativePageFindControllerTest {
    @Test fun previousFromFirstWaitsForLastPageMatch() = withFirstPartialResult { controller, partial ->
        val before = controller.state.value
        controller.step(-1)
        assertEquals(before, controller.state.value)
        val expanded = controller.state.first {
            it.matchCount.endsWith("+") && it.matchCount.substringAfter(" / ") != partial.matchCount.substringAfter(" / ")
        }
        assertTrue(expanded.matchCount.startsWith("1 / "))
        "5 / 5"
    }

    @Test fun nextStillVisitsKnownHitsAndWaitsAtTheFrontier() = withFirstPartialResult { controller, partial ->
        val known = partial.matchCount.substringAfter(" / ").removeSuffix("+").toInt()
        assertTrue(known in 1 until 5)
        for (ordinal in 2..known) {
            controller.step(1)
            assertEquals("$ordinal / $known+", controller.state.value.matchCount)
        }
        val before = controller.state.value
        controller.step(1)
        assertEquals(before, controller.state.value)
        val advanced = controller.state.first {
            it.matchCount.endsWith("+") && it.matchCount.startsWith("${known + 1} / ")
        }
        val matchCount = advanced.matchCount.substringAfter(" / ")
        controller.step(-1)
        assertEquals("$known / $matchCount", controller.state.value.matchCount)
        controller.step(1)
        assertEquals(advanced.matchCount, controller.state.value.matchCount)
        "${known + 1} / 5"
    }

    @Test fun clearingTheQueryDiscardsADeferredStep() = withFirstPartialResult { controller, _ ->
        controller.step(-1)
        controller.update("", true)
        assertEquals("", controller.state.value.count)
        assertFalse(controller.state.value.enabled)
        assertNull(controller.state.value.page)
        controller.update(query, true)
        "1 / 5"
    }

    private val query = "AllDoc /"

    private fun withFirstPartialResult(
        step: suspend (NativePageFindController, NativePageFindState) -> String,
    ) = ReaderPersistenceTest().Fixture().use { fixture ->
        val source = File(fixture.context.root, "page-find-frontier.pptx")
        fixture.context.assets.open("examples/office/office-guide.pptx").use { input ->
            source.outputStream().use { input.copyTo(it) }
        }
        fixture.launch(width = 0)
        fixture.act { it.open(Uri.fromFile(source)) }
        fixture.await { !it.loading && it.info?.supportsPageSearch == true }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        lateinit var controller: NativePageFindController
        try {
            runBlocking {
                withContext(Dispatchers.Main) {
                    val model = fixture.reader
                    controller = NativePageFindController(model, scope, model.documentId) { true }
                    withTimeout(20_000) {
                        // Register before scanning. Main dispatch runs the step at the scan's next yield.
                        val expected = async(start = CoroutineStart.UNDISPATCHED) {
                            val partial = controller.state.first { it.enabled && it.matchCount.endsWith("+") }
                            assertEquals(partial.matchCount, controller.state.value.matchCount)
                            step(controller, partial)
                        }
                        controller.update(query, true)
                        val settledCount = expected.await()
                        val settled = controller.state.first { it.enabled && !it.matchCount.endsWith("+") && it.page != null }
                        assertEquals(settledCount, settled.count)
                    }
                }
            }
        } finally {
            fixture.act { controller.close() }
            scope.cancel()
        }
    }
}
