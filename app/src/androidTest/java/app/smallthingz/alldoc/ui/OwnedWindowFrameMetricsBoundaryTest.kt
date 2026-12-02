package app.smallthingz.alldoc.ui

import android.app.Dialog
import android.os.HandlerThread
import android.view.ContextThemeWrapper
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Scalar admission/serialization tests: no shown window, listener registration, worker or gestures.
 * Reflection is restricted to our observer's constructor/storage/serializer. No framework internals.
 * Seeded values test the real serializer; they are not claimed as delivered FrameMetrics callbacks.
 */
class OwnedWindowFrameMetricsBoundaryTest {
    private val commonColumns = listOf("intendedVsyncNs", "totalNs", "firstDraw", "deadlineNs", "inputNs",
        "layoutMeasureNs", "drawNs", "animationNs", "uiDelayNs", "vsyncNs", "dropped")
    private val observerColumns = listOf("observerStartNs", "observerCpuStartNs", "observerCpuEndNs", "observerEndNs")
    private val pipelineColumns = listOf("syncNs", "commandIssueNs", "swapBuffersNs", "gpuNs")

    private class Fixture(val observer: OwnedWindowFrameMetrics) {
        private fun field(name: String) = OwnedWindowFrameMetrics::class.java.getDeclaredField(name)
            .apply { isAccessible = true }
        val capacity get() = field("capacity").getInt(observer)
        val stride get() = field("stride").getInt(observer)
        val samples get() = field("samples").get(observer) as LongArray
        var count: Int
            get() = field("count").getInt(observer)
            set(value) = field("count").setInt(observer, value)
        val drops get() = field("capacityDrops").getLong(observer)
        fun rows(observerTimings: Boolean): JSONObject = OwnedWindowFrameMetrics::class.java
            .getDeclaredMethod("appendRawRows", JSONObject::class.java, java.lang.Boolean.TYPE)
            .apply { isAccessible = true }
            .invoke(observer, JSONObject(), observerTimings) as JSONObject
        fun assertInactive() {
            assertFalse(field("registered").getBoolean(observer))
            assertEquals(Thread.State.NEW, (field("worker").get(observer) as HandlerThread).state)
        }
    }

    private fun fixture(worksheet: Boolean = true, pdfFling: Boolean = false,
        ordinary: Boolean = false, retainOrdinaryRows: Boolean = false, block: (Fixture) -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        lateinit var dialog: Dialog
        lateinit var value: Fixture
        instrumentation.runOnMainSync {
            // A never-shown Dialog supplies a real Window without launching an Activity or borrowing one.
            dialog = Dialog(ContextThemeWrapper(instrumentation.targetContext,
                android.R.style.Theme_Material_Light_NoActionBar))
            val constructor = OwnedWindowFrameMetrics::class.java.declaredConstructors
                .single { it.parameterTypes.size == 9 }.apply { isAccessible = true }
            val verifyOwner: () -> Unit = { throw AssertionError("Boundary fixture must never attach or verify a window") }
            value = Fixture(constructor.newInstance(requireNotNull(dialog.window), Long.MAX_VALUE,
                verifyOwner, 0, 60f, worksheet, pdfFling, ordinary, retainOrdinaryRows) as OwnedWindowFrameMetrics)
        }
        try {
            value.assertInactive()
            block(value)
        } finally {
            value.assertInactive()
            instrumentation.runOnMainSync { assertFalse("No WindowManager attachment", dialog.isShowing) }
        }
    }

    private fun names(array: JSONArray) = (0 until array.length()).map(array::getString)
    private fun legacy(row: Int, column: Int) = (row + 1L) * 100_000L + column
    private fun pipeline(row: Int, column: Int) =
        if (column == 3 && row % 2 == 0) -1L else 900_000_000L + row * 100L + column

    private fun seedWorksheetRow(fixture: Fixture, row: Int) {
        // Deliberately disjoint ranges catch shifted stride, overwritten CPU fields and row misjoins.
        for (column in 0 until 15) fixture.samples[row * fixture.stride + column] = legacy(row, column)
        for (column in 0 until 4) fixture.samples[row * fixture.stride + 15 + column] = pipeline(row, column)
    }

    private fun assertWorksheetRows(report: JSONObject, count: Int) {
        assertEquals(commonColumns + observerColumns, names(report.getJSONArray("rawColumns")))
        val extension = report.getJSONObject("pipelineTiming")
        assertEquals(1, extension.getInt("schema"))
        assertEquals(pipelineColumns, names(extension.getJSONArray("columns")))
        val raw = report.getJSONArray("rawRows")
        val sidecar = extension.getJSONArray("rows")
        assertEquals(count, raw.length())
        assertEquals(count, sidecar.length())
        for (row in 0 until count) {
            assertEquals(15, raw.getJSONArray(row).length())
            assertEquals(4, sidecar.getJSONArray(row).length())
            for (column in 0 until 15) assertEquals("legacy[$row,$column]",
                legacy(row, column), raw.getJSONArray(row).getLong(column))
            for (column in 0 until 4) assertEquals("pipeline[$row,$column]",
                pipeline(row, column), sidecar.getJSONArray(row).getLong(column))
        }
    }

    @Test fun emptyBufferDoesNotInventLegacyOrPipelineSamples() = fixture { value ->
        assertEquals(1024, value.capacity)
        assertEquals(19, value.stride)
        assertEquals(1024 * 19, value.samples.size)
        assertEquals(0, value.count)
        assertEquals(0L, value.drops)
        assertWorksheetRows(value.rows(observerTimings = true), 0)
        assertTrue(value.observer.hasSampleCapacity())
        assertEquals("Admission alone does not commit a sample", 0, value.count)
    }

    @Test fun noCallbacksProduceAnUnavailableRealWorksheetReportWithEmptyAlignedTables() = fixture { value ->
        assertEquals(0, value.count)
        // Synthetic phase boundaries only, in the report's monotonic domain; no input is dispatched.
        val end = System.nanoTime()
        check(end > 4L)
        val windows = listOf(
            OwnedWindowFrameMetrics.MovementWindow("pinch", end - 4L, end - 3L, 0, 1, 1L, 1L),
            OwnedWindowFrameMetrics.MovementWindow("pan", end - 2L, end - 1L, 0, 1, 1L, 1L),
        )
        // Exercise public detach -> worker closure -> aggregation, not the private raw-row helper.
        val report = value.observer.awaitWorksheetReport { windows }
        assertEquals("owned-worksheet-window-frame-metrics", report.getString("measurement"))
        assertEquals("unavailable", report.getString("status"))
        assertTrue(report.getBoolean("workerClosed"))
        assertTrue(report.getBoolean("accountingAvailable"))
        assertFalse(report.getBoolean("presentationTimestampKnown"))
        for (name in listOf("callbacksReceived", "samplesRetained", "deliveredFrames", "unattributedFrames",
            "capacityDrops", "frameworkReportDrops", "invalidDropCounts", "foreignWindowReports", "reportsAfterDeadline")) {
            assertEquals(name, 0L, report.getLong(name))
        }
        val phases = report.getJSONArray("phases")
        assertEquals(2, phases.length())
        for ((index, name) in listOf("pinch", "pan").withIndex()) {
            val phase = phases.getJSONObject(index)
            assertEquals(name, phase.getString("phase"))
            assertEquals("unavailable", phase.getString("status"))
            assertEquals("unavailable", phase.getString("deadlineStatus"))
            assertEquals(0, phase.getInt("ordinaryFrames"))
            assertEquals(0, phase.getInt("deadlineAvailableFrames"))
            assertTrue("Missing reports must not become zero deadline misses", phase.isNull("deadlineMisses"))
            val total = phase.getJSONObject("total")
            assertEquals(0, total.getInt("available"))
            assertFalse(total.has("p50Ns"))
            assertFalse(total.has("p95Ns"))
        }
        assertWorksheetRows(report, 0)
        assertEquals(0, value.count)
        assertArrayEquals(LongArray(value.samples.size), value.samples)
    }

    @Test fun everyRetainedRowIncludingLastCapacitySlotKeepsItsSidecarAligned() = fixture { value ->
        repeat(1024) { row ->
            assertTrue("slot $row must be admitted", value.observer.hasSampleCapacity())
            seedWorksheetRow(value, row)
            value.count = row + 1 // The same commit boundary used after scalar copying in the listener.
        }
        assertEquals(1024, value.count)
        assertEquals(0L, value.drops)
        assertWorksheetRows(value.rows(observerTimings = true), 1024)
    }

    @Test fun overflowCountsEachRejectedReportWithoutChangingRetainedRows() = fixture { value ->
        repeat(1024) { row -> seedWorksheetRow(value, row) }
        value.count = 1023
        assertTrue("The final slot is not an overflow", value.observer.hasSampleCapacity())
        assertEquals(0L, value.drops)
        value.count = 1024
        val before = value.samples.clone()
        assertFalse(value.observer.hasSampleCapacity())
        assertEquals(1L, value.drops)
        assertFalse(value.observer.hasSampleCapacity())
        assertEquals(2L, value.drops)
        assertEquals(1024, value.count)
        assertArrayEquals(before, value.samples)
        assertWorksheetRows(value.rows(observerTimings = true), 1024)
    }

    @Test fun gpuUnavailableBelow31NeverInvokesTheMetricReader() {
        for (api in listOf(28, 29, 30)) {
            assertEquals(-1L, OwnedWindowFrameMetrics.gpuDuration(api) {
                throw AssertionError("GPU_DURATION must not be queried on API$api")
            })
        }
        for (api in listOf(31, 36)) {
            var reads = 0
            assertEquals(123_456_789L, OwnedWindowFrameMetrics.gpuDuration(api) { reads++; 123_456_789L })
            assertEquals(1, reads)
            assertEquals("Unavailable framework value must stay unavailable", -1L,
                OwnedWindowFrameMetrics.gpuDuration(api) { -1L })
        }
    }

    @Test fun pdfFlingRetainsLegacy15ColumnsWithoutWorksheetSidecar() = fixture(pdfFling = true) { value ->
        assertEquals(1024, value.capacity)
        assertEquals(15, value.stride)
        repeat(2) { row -> repeat(15) { column -> value.samples[row * 15 + column] = legacy(row, column) } }
        value.count = 2
        val report = value.rows(observerTimings = true)
        assertFalse(report.has("pipelineTiming"))
        assertEquals(commonColumns + observerColumns, names(report.getJSONArray("rawColumns")))
        val rows = report.getJSONArray("rawRows")
        assertEquals(2, rows.length())
        repeat(2) { row ->
            assertEquals(15, rows.getJSONArray(row).length())
            repeat(15) { column -> assertEquals(legacy(row, column), rows.getJSONArray(row).getLong(column)) }
        }
    }

    @Test fun ordinaryTransitionKeepsIts11Or15ColumnLayoutAndOriginalPipelineSlots() {
        for (retain in listOf(false, true)) fixture(worksheet = false, ordinary = true, retainOrdinaryRows = retain) { value ->
            val width = if (retain) 15 else 11
            assertEquals(4096, value.capacity)
            assertEquals(width, value.stride)
            repeat(2) { row -> repeat(width) { column -> value.samples[row * width + column] = legacy(row, column) } }
            value.count = 2
            val report = value.rows(observerTimings = false)
            assertFalse(report.has("pipelineTiming"))
            assertEquals(commonColumns + if (retain) pipelineColumns else emptyList<String>(),
                names(report.getJSONArray("rawColumns")))
            val rows = report.getJSONArray("rawRows")
            assertEquals(2, rows.length())
            repeat(2) { row ->
                assertEquals(width, rows.getJSONArray(row).length())
                repeat(width) { column -> assertEquals(legacy(row, column), rows.getJSONArray(row).getLong(column)) }
            }
        }
    }
}
