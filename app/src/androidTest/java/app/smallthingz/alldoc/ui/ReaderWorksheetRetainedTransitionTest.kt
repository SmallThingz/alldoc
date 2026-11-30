package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.CancellationSignal
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.engine.DocumentSession
import app.smallthingz.alldoc.engine.SheetFrame
import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetInfo
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.engine.WorkbookInfo
import app.smallthingz.alldoc.sources.PreparedDocument
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.state.SheetPosition
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** The visible outgoing worksheet keeps its raster and pose until text is ready. */
@RunWith(AndroidJUnit4::class)
class ReaderWorksheetRetainedTransitionTest {
    @Test fun sheetSelectionBeforeTextKeepsTheOutgoingRasterAndPoseTogether() {
        for (returnToOriginal in listOf(false, true)) runCase(returnToOriginal)
    }

    private fun runCase(returnToOriginal: Boolean) {
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            val session = Workbook()
            val file = File(fixture.context.root, "retained-${UUID.randomUUID()}.xlsx").apply { writeText("fixture") }
            val uri = Uri.fromFile(file)
            val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString()
            val opener: suspend (CopySettings?, CancellationSignal) -> PreparedDocument = { _, signal ->
                signal.throwIfCanceled()
                PreparedDocument(hash, file.length(), file.name, session.info.mimeType, session, uri, null)
            }
            fixture.act { model ->
                ReaderModel::class.java.declaredMethods.single { it.name == "openDocument" }.apply { isAccessible = true }
                    .invoke(model, uri, null, opener)
            }
            fixture.await { !it.loading && it.sheetMode && it.sheetGeometry != null }
            try {
                launchReaderTestActivity().use { scenario ->
                    lateinit var route: NativeReaderDocumentRoute
                    scenario.onActivity { activity ->
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                        activity.setContentView(route.view)
                        route.bind(true)
                    }
                    await("Initial worksheet not shown") { onActivity(scenario) {
                        route.bind(true); findNative(route.view)?.isShown == true
                    } }
                    fixture.act { it.updateSheetPosition(SheetPosition(0, x = 1024.0)); it.flushDocumentState() }
                    await("Initial worksheet raster not ready") { onActivity(scenario) {
                        route.bind(true)
                        findNative(route.view)?.let { view ->
                            val region = boundFrame(view)?.viewport
                            view.currentPosition.x == 1024.0 && region?.sheet == 0 && region.x <= 1024.0 &&
                                region.x + region.width / region.scale > 1024.0
                        } == true
                    } }
                    var original: Bitmap? = null
                    scenario.onActivity { original = boundFrame(requireNotNull(findNative(route.view)))?.bitmap }
                    fixture.act {
                        it.selectSheet(1)
                        if (returnToOriginal) it.selectSheet(0)
                        it.chooseTextView()
                    }
                    assertTrue("Text extraction must be held before handoff", session.textEntered.await(5, TimeUnit.SECONDS))
                    scenario.onActivity {
                        route.bind(true)
                        val outgoing = requireNotNull(findNative(route.view)) { "Outgoing worksheet must remain visible" }
                        assertTrue(outgoing.isShown)
                        assertEquals("Outgoing frame must keep sheet A", 0, outgoing.currentPosition.sheet)
                        assertEquals("Outgoing frame and saved pose stay paired", 1024.0, outgoing.currentPosition.x, 0.0)
                        assertSame("Outgoing raster remains the original bitmap", original, boundFrame(outgoing)?.bitmap)
                        assertEquals(0, boundFrame(outgoing)?.viewport?.sheet)
                        val capture = Bitmap.createBitmap(outgoing.width, outgoing.height, Bitmap.Config.ARGB_8888)
                        try {
                            outgoing.draw(android.graphics.Canvas(capture))
                            val pixels = IntArray(capture.width * capture.height)
                            capture.getPixels(pixels, 0, capture.width, 0, 0, capture.width, capture.height)
                            assertTrue("Retained worksheet still draws its raster", pixels.count { it == Color.MAGENTA } > 1000)
                        } finally { capture.recycle() }
                        route.dispose()
                    }
                }
            } finally { session.releaseText.countDown() }
        }
    }

    private fun onActivity(scenario: ActivityScenario<ReaderTestActivity>, action: () -> Boolean): Boolean {
        var value = false
        scenario.onActivity { value = action() }
        return value
    }
    private fun findNative(view: View): NativeWorksheetView? {
        if (view is NativeWorksheetView) return view
        if (view is ViewGroup) for (index in 0 until view.childCount)
            findNative(view.getChildAt(index))?.let { return it }
        return null
    }
    private fun boundFrame(view: NativeWorksheetView): SheetFrame? =
        NativeWorksheetView::class.java.getDeclaredField("frame").apply { isAccessible = true }.get(view) as? SheetFrame
    private fun await(message: String, ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (ready()) return
            SystemClock.sleep(25)
        }
        fail(message)
    }

    private class Workbook : DocumentSession {
        override val info = DocumentInfo("Workbook", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "xlsx", 0, true, "STRUCTURED", supportsSheets = true)
        private val sheets = (0..1).map { SheetInfo(it, "Sheet $it", 100, 100, 100, 100,
            12000.0, 10000.0, showHeadings = false) }
        val textEntered = CountDownLatch(1)
        val releaseText = CountDownLatch(1)
        override fun workbook(signal: CancellationSignal) = WorkbookInfo(sheets, 0)
        override fun sheetGeometry(index: Int, signal: CancellationSignal) = SheetGeometry(sheets[index])
        override fun renderSheet(viewport: SheetViewport, settings: ThemeSettings, signal: CancellationSignal): Bitmap =
            Bitmap.createBitmap(viewport.width, viewport.height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
        override fun text(signal: CancellationSignal): String {
            textEntered.countDown()
            while (!releaseText.await(10, TimeUnit.MILLISECONDS)) signal.throwIfCanceled()
            return "Cell"
        }
        override fun json(signal: CancellationSignal) = "{}"
        override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap =
            error("Worksheets do not require pages")
        override fun close() = Unit
    }
}
