package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.graphics.Color
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.render.DocRenderCore
import app.smallthingz.alldoc.render.RenderProcess
import app.smallthingz.alldoc.render.WorkbookProcess
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class SheetRenderAdmissionBitmapTest {
    @Test fun rejectedDecodedBitmapIsRecycledAndAdmittedBitmapRetainsPixels() {
        val rejected = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        try {
            val admission = SheetRenderAdmission(setOf("fringe"))
            admission.updateMissingVisible(setOf("new-visible"))
            try {
                admission.afterDecode(rejected, Bitmap::recycle)
                fail("Superseded bitmap admitted")
            } catch (_: SheetRenderSuperseded) {
                assertTrue(rejected.isRecycled)
            }
        } finally { if (!rejected.isRecycled) rejected.recycle() }

        val retained = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        try {
            retained.eraseColor(Color.MAGENTA)
            val admission = SheetRenderAdmission(setOf("now-visible"))
            admission.updateMissingVisible(setOf("now-visible"))
            assertSame(retained, admission.afterDecode(retained, Bitmap::recycle))
            assertFalse(retained.isRecycled)
            assertEquals(Color.MAGENTA, retained.getPixel(3, 4))
        } finally { retained.recycle() }
    }

    @Test fun semanticWorksheetExplicitOriginalBorrowKeepsAuthoredPixelsAndOwnership() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        DocRenderCore.configure(context)
        val file = File.createTempFile("worksheet-reader-original-", ".xlsx", context.cacheDir)
        try {
            val bytes = instrumentation.context.assets.open("office/sample.xlsx").use { it.readBytes() }
            file.writeBytes(bytes)
            val signal = CancellationSignal()
            DocumentEngine.open(context, ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY),
                "sample.xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", signal).use { session ->
                val native = requireNotNull(session.nativeSheetRaster)
                val sheet = requireNotNull(session.workbook(signal)).sheets.first()
                val viewport = SheetViewport(sheet.index, 0.0, 0.0, 1.0, 192, 128)
                val original = ThemeSettings(ReadingMode.ORIGINAL)
                val dark = ThemeSettings(ReadingMode.ADAPTIVE, paper = false, tint = false)
                assertTrue(native.supportsOriginalSheetCapture(original))
                assertFalse("ReaderModel must use its deferred original cover instead of a second visible pass",
                    native.supportsOriginalSheetCapture(dark))
                val baseline = session.renderSheet(viewport, original, signal)
                try {
                    var calls = 0
                    val visible = native.renderSheetWithOriginal(viewport, dark, signal, null, { borrowed, _ ->
                        calls++
                        assertFalse(borrowed.isRecycled)
                        assertTrue("An original callback must never borrow semantic-dark pixels", baseline.sameAs(borrowed))
                    })
                    try {
                        assertEquals(1, calls)
                        assertFalse(visible.isRecycled)
                        assertFalse(baseline.isRecycled)
                    } finally { visible.recycle() }
                    val restored = session.renderSheet(viewport, original, signal)
                    try { assertTrue(baseline.sameAs(restored)) } finally { restored.recycle() }
                } finally { baseline.recycle() }
            }
            assertArrayEquals(bytes, file.readBytes())
        } finally { file.delete() }
    }

    @Test fun officeSessionRejectsBeforeOriginalCallbackAndRemainsUsableWithSameSignal() = officeAdmission(null)

    @Test fun requestTimingPreservesUnsentDrainedAndCancelledWorkerRequests() {
        org.junit.Assume.assumeTrue("Requires timing-enabled debug pair",
            app.smallthingz.alldoc.BuildConfig.DEBUG && app.smallthingz.alldoc.BuildConfig.READER_TIMING)
        val timing = WorksheetRequestTiming(true)
        try { officeAdmission(timing) } finally { timing.close() }
        val rows = timing.snapshot().records
        assertFalse(timing.snapshot().failed)
        assertEquals(0, timing.snapshot().dropped)
        assertEquals(listOf(WorksheetRequestTiming.Outcome.SUPERSEDED_BEFORE_WRITE,
            WorksheetRequestTiming.Outcome.SUPERSEDED_BEFORE_WRITE,
            WorksheetRequestTiming.Outcome.SUPERSEDED_AFTER_REPLY, WorksheetRequestTiming.Outcome.COMPLETE,
            WorksheetRequestTiming.Outcome.CANCELLED, WorksheetRequestTiming.Outcome.CANCELLED), rows.map { it.outcome })
        fun seen(row: Int, stage: WorksheetRequestTiming.Stage) = rows[row].times[stage.ordinal] != WorksheetRequestTiming.UNSET
        assertFalse(seen(0, WorksheetRequestTiming.Stage.EXCHANGE_START))
        assertFalse(seen(0, WorksheetRequestTiming.Stage.DECODE_START))
        assertFalse(seen(1, WorksheetRequestTiming.Stage.EXCHANGE_START))
        assertTrue(seen(2, WorksheetRequestTiming.Stage.EXCHANGE_END))
        assertTrue(seen(2, WorksheetRequestTiming.Stage.BOUNDS_END))
        assertFalse(seen(2, WorksheetRequestTiming.Stage.DECODE_START))
        assertTrue(seen(3, WorksheetRequestTiming.Stage.DECODE_END))
        assertFalse(seen(4, WorksheetRequestTiming.Stage.PERMIT_START))
        assertFalse(seen(5, WorksheetRequestTiming.Stage.EXCHANGE_START))
        assertNull(WorksheetRequestTiming.leased())
    }

    private fun officeAdmission(timing: WorksheetRequestTiming?) {
        fun <T> observed(block: () -> T): T {
            val token = timing?.reserve(false)
            try {
                return WorksheetRequestTiming.capture(token, block).also { token?.finish(WorksheetRequestTiming.Outcome.COMPLETE) }
            } catch (failure: SheetRenderSuperseded) {
                token?.finishSuperseded(); throw failure
            } catch (failure: OperationCanceledException) {
                token?.finish(WorksheetRequestTiming.Outcome.CANCELLED); throw failure
            } catch (failure: Throwable) {
                token?.finish(WorksheetRequestTiming.Outcome.FAILED); throw failure
            }
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        DocRenderCore.configure(context)
        val file = File.createTempFile("office-admission-", ".fixture", context.cacheDir)
        try {
            instrumentation.context.assets.open("office/sample.xlsx").use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            val signal = CancellationSignal()
            DocumentEngine.open(context, ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY),
                "sample.xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", signal).use { session ->
                assertTrue("Qualify the actual owned DocumentEngine result", session is OwnedSession)
                assertTrue("The notes wrapper remains in the production route", session.info.supportsNotes)
                val native = requireNotNull(session.nativeSheetRaster)
                val sheet = requireNotNull(session.workbook(signal)).sheets.single()
                val viewport = SheetViewport(sheet.index, 0.0, 0.0, 1.0, 128, 128)
                val appearance = ThemeSettings(ReadingMode.ORIGINAL)
                val active = WorkbookProcess::class.java.getDeclaredField("active").apply { isAccessible = true }
                val resident = requireNotNull(active.get(null))
                val nextId = resident.javaClass.getDeclaredField("nextId").apply { isAccessible = true }
                val firstId = nextId.getInt(resident)
                val admission = SheetRenderAdmission(setOf("fringe"))
                admission.updateMissingVisible(setOf("new-visible"))
                var originalCallbacks = 0
                try {
                    observed { native.renderSheetWithOriginal(viewport, appearance, signal, null,
                        { _, _ -> originalCallbacks++ }, admission) }
                    fail("OfficeSession admitted superseded work")
                } catch (_: SheetRenderSuperseded) {
                    assertEquals(0, originalCallbacks)
                    assertFalse(signal.isCanceled)
                    assertSame("Optional skip keeps the resident workbook", resident, active.get(null))
                    assertEquals("Obsolete optional work must not send a render command", firstId, nextId.getInt(resident))
                }
                val staleBeforeWrite = SheetRenderAdmission(emptySet<Unit>()) {
                    assertEquals("Check scale while owning the render permit", 0, RenderProcess.SLOT.availablePermits())
                    true
                }
                assertThrows(SheetRenderSuperseded::class.java) {
                    observed { native.renderSheetWithOriginal(viewport, appearance, signal, null,
                        { _, _ -> originalCallbacks++ }, staleBeforeWrite) }.recycle()
                }
                assertEquals("An already obsolete patch must never consume a render command ID",
                    firstId, nextId.getInt(resident))
                assertSame(resident, active.get(null))

                // Change the admission decision once the exchange has consumed its command ID.
                val checkedIds = mutableListOf<Int>()
                val staleInFlight = SheetRenderAdmission(emptySet<Unit>()) {
                    val id = nextId.getInt(resident)
                    checkedIds.add(id)
                    id != firstId
                }
                assertThrows(SheetRenderSuperseded::class.java) {
                    observed { native.renderSheetWithOriginal(viewport, appearance, signal, null,
                        { _, _ -> originalCallbacks++ }, staleInFlight) }.recycle()
                }
                assertEquals(listOf(firstId, firstId + 1), checkedIds)
                assertEquals(firstId + 1, nextId.getInt(resident))
                assertEquals(0, originalCallbacks)
                assertFalse(signal.isCanceled)
                assertSame("A drained reply must keep the workbook worker resident", resident, active.get(null))

                val currentScale = SheetRenderAdmission(emptySet<Unit>()) { false }
                val image = observed { native.renderSheetWithOriginal(viewport, appearance, signal, null,
                    { _, _ -> originalCallbacks++ }, currentScale) }
                try {
                    assertSame(resident, active.get(null))
                    assertEquals("The current request must decode the next reply on the same pipe",
                        firstId + 2, nextId.getInt(resident))
                    assertEquals(1, originalCallbacks)
                    assertEquals(128, image.width)
                    assertEquals(128, image.height)
                    assertFalse(image.isRecycled)
                    assertFalse(signal.isCanceled)
                } finally { image.recycle() }
                assertThrows(OperationCanceledException::class.java) {
                    observed { native.renderSheetWithOriginal(viewport, appearance, CancellationSignal().apply { cancel() },
                        null, { _, _ -> fail("Cancelled work reached the original callback") }) }
                }
                val cancelled = CancellationSignal()
                val cancelledBeforeWrite = SheetRenderAdmission(emptySet<Unit>()) {
                    cancelled.cancel()
                    true
                }
                assertThrows(OperationCanceledException::class.java) {
                    observed { native.renderSheetWithOriginal(viewport, appearance, cancelled, null,
                        { _, _ -> fail("Cancelled work reached the original callback") }, cancelledBeforeWrite) }.recycle()
                }
                assertEquals("Cancellation at admission must leave the command unsent", firstId + 2, nextId.getInt(resident))
                assertEquals(1, originalCallbacks)
                assertFalse("Local cancellation does not cancel the retained session signal", signal.isCanceled)
            }
        } finally { file.delete() }
    }
}
