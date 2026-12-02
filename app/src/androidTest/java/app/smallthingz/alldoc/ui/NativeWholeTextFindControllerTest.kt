package app.smallthingz.alldoc.ui

import android.net.Uri
import android.os.SystemClock
import app.smallthingz.alldoc.core.TexSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class NativeWholeTextFindControllerTest {
    @Test fun searchesCompleteSourceAndWrapsWithoutRetainingOldQuery() =
        ReaderPersistenceTest().Fixture().use { fixture ->
            val source = File(fixture.context.root, "native-find.tex")
            source.bufferedWriter().use { output ->
                repeat(8500) { line ->
                    output.append("% Line ").append(line.toString()).append(" ")
                    output.append("abcdefghijklmnopqrstuvwxyz0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ")
                    if (line == 0 || line == 4250 || line == 8499) output.append(" NeedleXYZ")
                    output.append('\n')
                }
            }
            assertTrue(source.length() > 512 * 1024)
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(source), mimeHint = TexSource.MIME) }
            fixture.await { !it.loading && it.info?.let { info -> info.format == TexSource.FORMAT && info.windowedText } == true }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            lateinit var controller: NativeWholeTextFindController
            try {
                fixture.act { model ->
                    controller = NativeWholeTextFindController(scope, model, model.documentId) { true }
                    controller.search("NeedleXYZ", true)
                }
                await { controller.state.value.count == "1 / 3" }
                assertNotNull(controller.state.value.highlight)
                fixture.act { controller.step(-1) }
                await { controller.state.value.count == "3 / 3" }
                fixture.act { assertTrue("Last match must navigate beyond the first page", it.page > 0) }
                fixture.act { controller.step(1) }
                await { controller.state.value.count == "1 / 3" }
                fixture.act { controller.search("absent phrase", true) }
                await { controller.state.value.count == "No matches" }
                assertNull(controller.state.value.highlight)
                assertFalse(controller.state.value.enabled)
                assertNull(controller.state.value.failureDetails)
                fixture.act {
                    controller.search("NeedleXYZ", true)
                    controller.search("NeedleXYZ", false)
                    controller.retry()
                }
                assertEquals("", controller.state.value.count)
                assertNull(controller.state.value.highlight)
                fixture.act { model ->
                    model.setAppVisible(false)
                    controller.search("NeedleXYZ", true)
                }
                await { controller.state.value.unavailable }
                val details = requireNotNull(controller.state.value.failureDetails)
                assertTrue(details.contains("Searching the complete document"))
                assertTrue("A nullable reader admission is disclosed distinctly", details.contains("returned no result"))
                assertFalse(controller.state.value.enabled)
                fixture.act { controller.search("", true) }
                assertEquals("", controller.state.value.count)
                assertNull(controller.state.value.failureDetails)
                fixture.act { it.setAppVisible(true) }
            } finally {
                fixture.act { controller.close() }
                scope.cancel()
            }
        }

    @Test fun resumingRebuildsTheSelectedHitAndPreservesTheReadingPosition() =
        ReaderPersistenceTest().Fixture().use { fixture ->
            val query = "NeedleXYZ"
            val source = File(fixture.context.root, "native-find-resume.tex")
            source.bufferedWriter().use { output ->
                output.appendLine("% $query")
                repeat(160) { output.appendLine("% intervening source line $it") }
                output.appendLine("% $query")
            }
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(source), mimeHint = TexSource.MIME) }
            fixture.await { !it.loading && it.info?.let { info -> info.windowedText && info.pageCount > 1 } == true }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            lateinit var controller: NativeWholeTextFindController
            try {
                fixture.act { model ->
                    controller = NativeWholeTextFindController(scope, model, model.documentId) { true }
                    controller.search(query, true)
                }
                await { controller.state.value.count == "1 / 2" }
                fixture.act { controller.step(-1) }
                await { controller.state.value.count == "2 / 2" }
                val matchedPage = requireNotNull(controller.state.value.highlight).page
                assertTrue(matchedPage > 0)

                var readingRevision = -1L
                fixture.act { model ->
                    model.goToPage(0)
                    model.updatePagePosition(0, .4f)
                    readingRevision = model.pagePositionRevision
                    controller.search(query, false)
                    assertNull(controller.state.value.highlight)
                    controller.search(query, true)
                }
                await { controller.state.value.count == "2 / 2" }
                val restored = requireNotNull(controller.state.value.highlight)
                assertEquals(matchedPage, restored.page)
                assertFalse(restored.reveal)
                fixture.act { model ->
                    assertEquals(0, model.anchorPage)
                    assertEquals(.4f, model.pageFraction, .001f)
                    assertEquals(readingRevision, model.pagePositionRevision)
                    controller.step(1)
                }
                await { controller.state.value.count == "1 / 2" }
                assertTrue(requireNotNull(controller.state.value.highlight).reveal)
                fixture.act { assertTrue(it.pagePositionRevision > readingRevision) }
            } finally {
                fixture.act { controller.close() }
                scope.cancel()
            }
        }

    private fun await(ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (!ready()) {
            assertTrue("Timed out waiting for complete text search", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(25)
        }
    }
}
