package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Rect
import android.net.Uri
import android.os.CancellationSignal
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.DocumentEngine
import app.smallthingz.alldoc.engine.DocumentFontRefreshableSession
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.engine.DocumentSession
import app.smallthingz.alldoc.engine.NativeSheetRaster
import app.smallthingz.alldoc.engine.NativeSheetRasterSource
import app.smallthingz.alldoc.engine.OwnedSession
import app.smallthingz.alldoc.engine.PreparedFontSession
import app.smallthingz.alldoc.engine.SheetCellRange
import app.smallthingz.alldoc.engine.SheetFrame
import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetInfo
import app.smallthingz.alldoc.engine.SheetOriginalLifetime
import app.smallthingz.alldoc.engine.SheetRaster
import app.smallthingz.alldoc.engine.SheetRenderAdmission
import app.smallthingz.alldoc.engine.SheetRenderSuperseded
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.engine.WorkbookInfo
import app.smallthingz.alldoc.engine.WorksheetPatchPixels
import app.smallthingz.alldoc.engine.withDocumentNotes
import app.smallthingz.alldoc.engine.nativeSheetRaster
import app.smallthingz.alldoc.fonts.DocumentFontSnapshot
import app.smallthingz.alldoc.sources.OwnedHeadlessGuard
import app.smallthingz.alldoc.sources.PreparedDocument
import app.smallthingz.alldoc.state.DocumentMetadata
import app.smallthingz.alldoc.state.DocumentState
import app.smallthingz.alldoc.state.DocumentViewMode
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.state.SheetPosition
import app.smallthingz.alldoc.theme.ImageTreatment
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.RasterRegion
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real model, cancellation and hash-bound state with a controllable worker session; no shared-device touches. */
@RunWith(AndroidJUnit4::class)
class ReaderWorksheetModelTest {
    private fun fixture() = ReaderPersistenceTest().Fixture().also { it.launch(width = 0) }
    private fun covers(frame: SheetFrame?, request: SheetViewport): Boolean =
        frame != null && worksheetRegionsCover(request, frame.regions.size) { frame.regions[it].viewport }
    private fun ReaderPersistenceTest.Fixture.file(name: String = "workbook.xlsx") =
        File(context.root, name).apply { writeText("Worksheet fixture " + UUID.randomUUID()) }

    private fun ReaderPersistenceTest.Fixture.open(session: DocumentSession, file: File, awaitSheet: Boolean = true) {
        val uri = Uri.fromFile(file)
        val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString()
        val opener: suspend (CopySettings?, CancellationSignal) -> PreparedDocument = { _, signal ->
            signal.throwIfCanceled()
            PreparedDocument(hash, file.length(), file.name, session.info.mimeType, session, uri, null)
        }
        act { reader ->
            // Exercise the normal publication/restore path without depending on a native parser in scheduler tests.
            val method = ReaderModel::class.java.declaredMethods.single { it.name == "openDocument" }
            method.isAccessible = true
            method.invoke(reader, uri, null, opener)
        }
        await { assertNull(it.sheetsError); !it.loading && it.info != null && (!awaitSheet || it.sheetMode && it.sheetGeometry != null) }
    }

    private fun ReaderPersistenceTest.Fixture.owned(session: DocumentSession): DocumentSession {
        val snapshot = file("owned-sheet-snapshot.xlsx")
        return OwnedSession(withDocumentNotes(session, snapshot), snapshot)
    }

    @Test fun upperWorkFollowsOrdinaryPublicationAndNeverJoinsTheTransitionFallback() = fixture().use { fixture ->
        val session = FakeWorkbook()
        fixture.open(session, fixture.file())
        val ordinary = SheetViewport(3, 0.0, 1024.0, 1.0, 512, 512)
        val upper = SheetViewport(3, 0.0, 960.0, 1.0, 512, 576)
        val ordinaryStarted = CountDownLatch(1)
        val releaseOrdinary = CountDownLatch(1)
        val upperStarted = CountDownLatch(1)
        val releaseUpper = CountDownLatch(1)
        session.before = { viewport, signal ->
            if (viewport.scale == 1.0 && viewport.y == 1024.0) {
                ordinaryStarted.countDown()
                awaitRelease(releaseOrdinary, signal)
            } else if (viewport.scale == 1.0 && viewport.y == 512.0) {
                upperStarted.countDown()
                awaitRelease(releaseUpper, signal)
            }
        }
        try {
            fixture.act { it.requestSheetViewport(ordinary, upperViewport = upper, upperSafeHeight = 512.0) }
            assertTrue("The cold worker must start the ordinary tile", ordinaryStarted.await(5, TimeUnit.SECONDS))
            assertEquals("The upper tile must wait", 1L, upperStarted.count)
            releaseOrdinary.countDown()
            assertTrue("The upper tile may run after ordinary publication", upperStarted.await(5, TimeUnit.SECONDS))
            lateinit var body: SheetFrame
            fixture.act { reader ->
                body = requireNotNull(reader.sheetFrame)
                assertTrue(covers(body, ordinary))
                assertNull(reader.sheetsError)
                assertTrue(reader.worksheetUpperRegions().isEmpty())
            }
            releaseUpper.countDown()
            fixture.await { it.worksheetUpperRegions().isNotEmpty() }
            fixture.act { reader ->
                assertSame("The ready upper tile is not part of the published fallback", body, reader.sheetFrame)
                val extra = reader.worksheetUpperRegions().single()
                assertEquals("Retain only the requested seam plus its sampling margin", 959.0, extra.viewport.y, 0.0)
                assertEquals(65, extra.bitmap.height)
                assertTrue(body.regions.none { it.bitmap === extra.bitmap })
            }
            val zoom = ordinary.copy(scale = 1.05)
            val nextUpper = upper.copy(scale = 1.05)
            val nextEntered = CountDownLatch(1)
            val nextRelease = CountDownLatch(1)
            try {
                session.before = { _, signal -> nextEntered.countDown(); awaitRelease(nextRelease, signal) }
                fixture.act { it.requestSheetViewport(zoom, upperViewport = nextUpper, upperSafeHeight = 512.0 / 1.05) }
                assertTrue(nextEntered.await(5, TimeUnit.SECONDS))
                fixture.act { reader ->
                    assertSame(body, reader.sheetFrame)
                    assertTrue(reader.worksheetUpperRegions().isEmpty())
                    assertTrue(reader.sheetCache().keys.none { it.scale == 1.0 && it.gridY == 1L })
                    assertNull(reader.sheetsError)
                }
            } finally { nextRelease.countDown() }
            fixture.await { covers(it.sheetFrame, zoom) && it.worksheetUpperRegions().isNotEmpty() }
            val newAppearanceStarted = CountDownLatch(1)
            val releaseAppearance = CountDownLatch(1)
            lateinit var zoomFrame: SheetFrame
            try {
                session.before = { _, signal -> newAppearanceStarted.countDown(); awaitRelease(releaseAppearance, signal) }
                fixture.act { reader ->
                    zoomFrame = requireNotNull(reader.sheetFrame)
                    reader.setAppearance(ThemeSettings(mode = ReadingMode.SEPIA))
                }
                assertTrue(newAppearanceStarted.await(5, TimeUnit.SECONDS))
                fixture.act { reader ->
                    assertSame(zoomFrame, reader.sheetFrame)
                    assertTrue(reader.worksheetUpperRegions().isEmpty())
                    assertNull(reader.sheetsError)
                }
            } finally { releaseAppearance.countDown() }
            fixture.await { assertNull(it.sheetsError); it.sheetFrame !== zoomFrame && covers(it.sheetFrame, zoom) && !it.sheetsLoading }
        } finally {
            releaseOrdinary.countDown()
            releaseUpper.countDown()
        }
    }

    @Test(timeout = 75_000)
    fun frozenSeamRetainsItsPaintAcrossPinchAndAppearanceAndRetryRewarmsAtRest(): Unit = fixture().use { fixture ->
        val workbook = FakeWorkbook(frozenRows = 5, showHeadings = false)
        val theme = ThemeSettings(mode = ReadingMode.SEPIA)
        val nextTheme = ThemeSettings(mode = ReadingMode.ADAPTIVE_LIGHT)
        val width = 280
        val runway = 100
        val height = 520
        val body = height - runway
        fixture.open(workbook, fixture.file())
        fixture.act { it.setAppearance(theme) }
        val reader = fixture.reader
        val geometry = requireNotNull(reader.sheetGeometry)
        launchReaderTestActivity().use { scenario ->
            lateinit var view: NativeWorksheetView
            lateinit var pose: SheetPosition
            scenario.onActivity { activity ->
                view = NativeWorksheetView(activity).apply { acceptsUpperRunway = { true }; isFocusable = false }
                activity.setContentView(view, ViewGroup.LayoutParams(width, height))
                val density = view.resources.displayMetrics.density.toDouble()
                pose = SheetPosition(3, 0.0, 884.001, (1.00001 / density).toFloat())
                view.setLeadingRunway(runway)
                view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                view.layout(0, 0, width, height)
            }
            val density = view.resources.displayMetrics.density.toDouble()
            fun request(model: ReaderModel) {
                val scale = worksheetScale(pose.zoom, density)
                val visible = SheetViewport(3, pose.x, pose.y, scale, width, body)
                val upper = visible.copy(y = pose.y - runway / scale, height = height)
                val required = planFrozenWorksheetTiles(geometry, visible, null).visible
                val optional = planFrozenWorksheetTiles(geometry, upper, body / scale).visible - required.toSet()
                assertEquals(setOf(0L, 2L), required.map { it.key.gridY }.toSet())
                assertEquals(setOf(1L), optional.map { it.key.gridY }.toSet())
                model.requestSheetViewport(visible, upperViewport = upper, upperSafeHeight = body / scale)
            }
            val style = NativeWorksheetView.Style(Color.WHITE, Color.WHITE, Color.BLACK, Color.GRAY, Color.BLUE, 12f, 500)
            val actions = NativeWorksheetView.Actions(allowed = { true }, position = {}, request = { _, _, _, _ -> null },
                viewport = { _, _ -> }, settled = {}, direction = {}, tap = {}, reveal = { false },
                select = { _, _, _ -> }, selection = { null }, selectionAnchor = { null }, selectionFocus = { null },
                textOpen = { false }, copy = { false }, focus = {}, layout = { _, _ -> },
                upperRegions = { reader.worksheetUpperRegions() },
                preparedUpperRegions = { reader.worksheetUpperRegions(allowOutgoing = false) })
            fun bind() = view.bind(reader.documentId, geometry, pose, reader.sheetFrame, null, null, null,
                true, false, null, false, style, actions, showFrozenPanes = true)
            fun assertSeam(color: Int) = scenario.onActivity {
                bind()
                val sample = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
                try {
                    view.draw(Canvas(sample).apply { translate(-60f, -152f) })
                    assertEquals("The armed projection must keep the authored seam at y=152", color, sample.getPixel(0, 0))
                } finally { sample.recycle() }
            }
            fun isUpper(viewport: SheetViewport) =
                viewport.y * viewport.scale >= WORKSHEET_TILE_EDGE && viewport.y * viewport.scale < 2.0 * WORKSHEET_TILE_EDGE
            var seam = Color.MAGENTA
            workbook.color = { if (isUpper(it)) seam else Color.GREEN }
            try {
                fixture.act(::request)
                fixture.await { it.worksheetUpperRegions().size == 1 && !it.sheetsLoading }
                lateinit var initial: SheetRaster
                fixture.act { initial = it.worksheetUpperRegions().single() }
                scenario.onActivity {
                    bind()
                    assertTrue(view.fullUpperProjectionCovered())
                    view.applyUpperChromeFrame(.01f, true, 0)
                    view.applyUpperChromeFrame(1f, false, 0)
                }
                assertSeam(Color.MAGENTA)

                val oldPose = pose
                val nextZoom = oldPose.zoom * 1.01f
                val oldScale = worksheetScale(oldPose.zoom, density)
                val newScale = worksheetScale(nextZoom, density)
                pose = oldPose.copy(y = oldPose.y + 200.0 / oldScale - 200.0 / newScale, zoom = nextZoom)
                fixture.act { model ->
                    model.setSheetZooming(true)
                    request(model)
                    assertSame(initial, model.worksheetUpperRegions().single())
                    assertEquals(oldScale, model.sheetFrame?.viewport?.scale ?: 0.0, 0.0)
                    assertNull(model.sheetsError)
                }
                assertSeam(Color.MAGENTA)
                fixture.act { it.setSheetZooming(false) }
                fixture.await { it.sheetFrame?.viewport?.scale == newScale &&
                    it.worksheetUpperRegions().singleOrNull()?.viewport?.scale == newScale }
                assertSeam(Color.MAGENTA)

                val enteredBody = CountDownLatch(1)
                val releaseBody = CountDownLatch(1)
                val enteredUpper = CountDownLatch(1)
                val releaseUpper = CountDownLatch(1)
                lateinit var oldUpper: SheetRaster
                lateinit var oldBody: SheetFrame
                try {
                    fixture.act {
                        oldUpper = it.worksheetUpperRegions().single()
                        oldBody = requireNotNull(it.sheetFrame)
                        workbook.before = { viewport, signal ->
                            if (isUpper(viewport)) {
                                enteredUpper.countDown()
                                awaitRelease(releaseUpper, signal)
                            } else {
                                enteredBody.countDown()
                                awaitRelease(releaseBody, signal)
                            }
                        }
                        seam = Color.BLUE
                        it.setAppearance(nextTheme)
                    }
                    assertTrue(enteredBody.await(5, TimeUnit.SECONDS))
                    fixture.act {
                        assertSame(oldUpper, it.worksheetUpperRegions().single())
                        assertTrue(it.worksheetUpperRegions(allowOutgoing = false).isEmpty())
                        assertSame(oldBody, it.sheetFrame)
                    }
                    assertSeam(Color.MAGENTA)
                    releaseBody.countDown()
                    assertTrue(enteredUpper.await(5, TimeUnit.SECONDS))
                    fixture.act { assertNotSame(oldBody, it.sheetFrame); assertSame(oldUpper, it.worksheetUpperRegions().single()) }
                    assertSeam(Color.MAGENTA)
                } finally {
                    releaseBody.countDown()
                    releaseUpper.countDown()
                }
                fixture.await { it.worksheetUpperRegions().singleOrNull()?.bitmap !== oldUpper.bitmap &&
                    it.worksheetUpperRegions().size == 1 }
                assertSeam(Color.BLUE)

                workbook.before = { viewport, _ -> if (!isUpper(viewport)) throw IOException("owned body failure") }
                fixture.act { it.setAppearance(theme) }
                fixture.await { it.sheetsError != null }
                workbook.before = { _, _ -> }
                workbook.requests.clear()
                fixture.act { it.retrySheet() } // Exact callback used by the mounted worksheet's Retry control.
                fixture.await { assertNull(it.sheetsError); it.worksheetUpperRegions().size == 1 && !it.sheetsLoading }
                val retry = workbook.requests.toList()
                assertTrue(retry.isNotEmpty() && !isUpper(retry.first()) && retry.any(::isUpper))
                assertSeam(Color.BLUE)
            } finally { scenario.onActivity { view.release() } }
        }
    }

    @Test(timeout = 70_000)
    fun armedZoomReplacesItsUpperBorrowWithoutEvictingHistoryWhenTheActualBatchFits() =
        checkFrozenZoomRecovery(480, 420, 100, 64L * 1024 * 1024 / 6, 152, 2, 1, 2)

    @Test(timeout = 80_000)
    fun wideArmedZoomKeepsThePreviouslyPaintedSeamAndUsesCompactReplacement() =
        checkFrozenZoomRecovery(3450, 980, 160, 96L * 1024 * 1024, 200, 21, 7, 21)

    @Test(timeout = 80_000)
    fun wideArmedZoomCanReplaceWithoutSpendingItsOutgoingBorrowOrHistory() =
        checkFrozenZoomRecovery(3400, 900, 160, 96L * 1024 * 1024, 200, 21, 7, 21)

    private fun checkFrozenZoomRecovery(width: Int, body: Int, runway: Int, budget: Long, probeY: Int,
        ordinaryCount: Int, extraCount: Int, remainingOldKeys: Int) =
        withMountedSeam(width, body, runway, budget, cameraX = 0.0) { seam ->
            val old = seam.warmAndArm(ordinaryCount, extraCount)
            val oldScale = seam.scale()
            val before = seam.camera()
            val enteredRequired = CountDownLatch(1)
            val releaseRequired = CountDownLatch(1)
            val enteredUpper = CountDownLatch(1)
            val releaseUpper = CountDownLatch(1)
            try {
                seam.workbook.before = { port, signal ->
                    if (port.scale != oldScale) {
                        if (isSeamPatch(port)) {
                            enteredUpper.countDown()
                            awaitRelease(releaseUpper, signal)
                        } else {
                            enteredRequired.countDown()
                            awaitRelease(releaseRequired, signal)
                        }
                    }
                }
                seam.zoomBy(if (ordinaryCount == 2) 1.01f else 1.05f)
                seam.submit()
                assertTrue(enteredRequired.await(7, TimeUnit.SECONDS))
                seam.fixture.act {
                    assertSame(old, it.sheetFrame)
                    assertEquals(extraCount, it.worksheetUpperRegions().size)
                    assertTrue(it.worksheetUpperRegions(allowOutgoing = false).isEmpty())
                }
                seam.assertProbe(probeY, Color.MAGENTA, lifted = true, alternate = before)
                releaseRequired.countDown()
                assertTrue("The replacement must dispatch without another viewport change",
                    enteredUpper.await(7, TimeUnit.SECONDS))
                seam.fixture.act { reader ->
                    assertNotSame(old, reader.sheetFrame)
                    val frame = requireNotNull(reader.sheetFrame)
                    assertEquals(ordinaryCount, frame.regions.size)
                    val residents = reader.sheetCache()
                    assertEquals(remainingOldKeys, residents.keys.count { it.scale == oldScale })
                    assertTrue(frame.regions.all { raster -> residents.values.any { it.bitmap === raster.bitmap } })
                    assertTrue(old.regions.none { it.bitmap.isRecycled })
                    assertEquals(extraCount, reader.worksheetUpperRegions().size)
                    assertNull(reader.sheetsError)
                }
                seam.assertProbe(probeY, Color.MAGENTA, lifted = true, alternate = before)
                releaseUpper.countDown()
                seam.awaitPrepared(extraCount)
                seam.assertProbe(probeY, Color.MAGENTA, lifted = true)
                seam.restartFade()
                seam.assertProbe(probeY, Color.MAGENTA, lifted = true)
            } finally {
                releaseRequired.countDown()
                releaseUpper.countDown()
            }
        }

    @Test(timeout = 65_000)
    fun onePixelPanKeepsTheCachedPartOfTheArmedSeamThroughOrdinaryFirstRefinement() =
        withMountedSeam(280, 420, 100, 32L * 1024 * 1024, cameraX = 231.5) { seam ->
            seam.warmAndArm(2, 1)
            val ordinaryEntered = CountDownLatch(1)
            val releaseOrdinary = CountDownLatch(1)
            val upperEntered = CountDownLatch(1)
            val releaseUpper = CountDownLatch(1)
            try {
                seam.workbook.before = { port, signal ->
                    if (port.x * port.scale >= 511.5) {
                        if (isSeamPatch(port)) {
                            upperEntered.countDown()
                            awaitRelease(releaseUpper, signal)
                        } else {
                            ordinaryEntered.countDown()
                            awaitRelease(releaseOrdinary, signal)
                        }
                    }
                }
                seam.panBy(1.0)
                seam.submit()
                assertTrue(ordinaryEntered.await(7, TimeUnit.SECONDS))
                assertEquals(1L, upperEntered.count)
                seam.assertProbe(152, Color.MAGENTA, lifted = true)
                releaseOrdinary.countDown()
                assertTrue(upperEntered.await(7, TimeUnit.SECONDS))
                seam.assertProbe(152, Color.MAGENTA, lifted = true)
                releaseUpper.countDown()
                seam.awaitPrepared(2)
                seam.assertProbe(152, Color.MAGENTA, lifted = true)
            } finally {
                releaseOrdinary.countDown()
                releaseUpper.countDown()
            }
        }

    @Test(timeout = 75_000)
    fun budgetLimitedOnePixelAndHundredPixelPansPaintAndHitTheNewRightSeam() {
        for (delta in listOf(1.0, 100.0)) {
            withMountedSeam(3800, 1130, 160, 96L * WORKSHEET_TILE_BYTES, cameraX = 295.5) { seam ->
                seam.warmAndArm(24, 8)
                val oldCamera = seam.camera()
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                try {
                    seam.workbook.before = { port, signal ->
                        if (isSeamPatch(port) && port.x * port.scale > 4095.5) {
                            entered.countDown()
                            awaitRelease(release, signal)
                        }
                    }
                    seam.panBy(delta)
                    seam.submit()
                    assertTrue("The new upper column must enter at the stationary commanded pan",
                        entered.await(7, TimeUnit.SECONDS))
                    val probe = if (delta == 1.0) 3799 else 3750
                    seam.assertProbe(200, Color.MAGENTA, lifted = true, x = probe, expectedPresented = oldCamera)
                    release.countDown()
                    seam.awaitPrepared(9)
                    seam.fixture.act { reader ->
                        assertEquals(27, requireNotNull(reader.sheetFrame).regions.size)
                        val edge = reader.worksheetUpperRegions(false).maxBy { it.viewport.x }
                        assertTrue(edge.bitmap.allocationByteCount <= 634_048)
                        assertTrue(edge.viewport.width < WORKSHEET_TILE_EDGE)
                    }
                    seam.assertProbe(200, Color.MAGENTA, lifted = true, x = probe)
                } finally { release.countDown() }
            }
        }
    }

    @Test(timeout = 65_000)
    fun alreadyArmedTightDemandKeepsTheSamePaintAndHitWithoutDispatchingOverCap() =
        withMountedSeam(280, 420, 100, 8L * WORKSHEET_TILE_BYTES, cameraX = 0.0,
            usePaddedRequest = false) { seam ->
            val old = seam.warmAndArm(2, 1)
            seam.assertProbe(152, Color.MAGENTA, lifted = true)
            seam.fixture.await { !it.sheetWorkerRunning() }
            seam.workbook.requests.clear()
            seam.fixture.act { reader ->
                setWorksheetBudget(reader, 7L * WORKSHEET_TILE_BYTES)
                reader.setAppearance(ThemeSettings(mode = ReadingMode.ADAPTIVE_LIGHT))
            }
            seam.fixture.await { !it.sheetWorkerRunning() }
            seam.fixture.act {
                assertSame(old, it.sheetFrame)
                assertNull(it.sheetsError)
                assertTrue(it.worksheetUpperRegions(false).isEmpty())
            }
            assertTrue("The smallest mandatory batch plus the live seam exceeds seven slots",
                seam.workbook.requests.isEmpty())
            seam.assertProbe(152, Color.MAGENTA, lifted = true)
        }

    @Test(timeout = 60_000)
    fun detachedPublishedBorrowNarrowsMandatoryBatchAfterUpperWithdrawal() = fixture().use { fixture ->
        val workbook = FakeWorkbook()
        val old = SheetViewport(3, 0.0, 0.0, 1.0, 1024, 1024)
        val next = SheetViewport(3, 0.0, 0.0, 2.0, 1536, 1024)
        fixture.open(workbook, fixture.file())
        fixture.act {
            setWorksheetBudget(it, 24L * WORKSHEET_TILE_BYTES)
            it.setAppearance(ThemeSettings(mode = ReadingMode.SEPIA))
            it.requestSheetViewport(old, upperViewport = old, upperSafeHeight = 1024.0)
        }
        fixture.await { it.sheetFrame?.regions?.size == 4 && !it.sheetsLoading }
        val detached = Bitmap.createBitmap(1536, 1024, Bitmap.Config.ARGB_8888)
        val raster = SheetRaster(detached, old.copy(width = detached.width, height = detached.height))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        lateinit var original: SheetFrame
        try {
            workbook.requests.clear()
            workbook.before = { port, signal ->
                if (port.scale == 2.0) { entered.countDown(); awaitRelease(release, signal) }
            }
            fixture.act { reader ->
                original = requireNotNull(reader.sheetFrame)
                val field = ReaderModel::class.java.getDeclaredField("sheetPaintBorrows").apply { isAccessible = true }
                val ledger = field.get(reader) as WorksheetPublishedBorrowLedger
                ledger.publish(listOf(raster, raster)) { it.bitmap.allocationByteCount.toLong() }
                assertEquals(6L * WORKSHEET_TILE_BYTES, ledger.outsideBytes(original.regions))
                assertEquals(0L, ledger.outsideBytes(original.regions + raster))
                reader.requestSheetViewport(next)
            }
            assertTrue(entered.await(7, TimeUnit.SECONDS))
            val batch = workbook.requests.first { it.scale == 2.0 }
            assertEquals(1024, batch.width)
            assertEquals(512, batch.height)
            assertTrue(worksheetRequiredPatchReserve(batch) +
                (4 + 6 + 6) * WORKSHEET_TILE_BYTES <= 24L * WORKSHEET_TILE_BYTES)
            fixture.act { assertSame(original, it.sheetFrame); assertFalse(detached.isRecycled) }
            release.countDown()
            fixture.await { it.sheetFrame?.viewport?.scale == 2.0 && it.sheetFrame?.regions?.size == 6 }
            assertFalse(detached.isRecycled)
        } finally {
            release.countDown()
            // Synthetic published identity is never handed to the View or renderer.
            detached.recycle()
        }
    }

    @Test(timeout = 60_000)
    fun freshSheetFirstBatchChargesTheStillBorrowedPreviousSheet() = fixture().use { fixture ->
        val workbook = FakeWorkbook()
        val old = SheetViewport(3, 0.0, 0.0, 1.0, 1536, 1024)
        val fresh = old.copy(sheet = 1)
        fixture.open(workbook, fixture.file())
        fixture.act {
            setWorksheetBudget(it, 24L * WORKSHEET_TILE_BYTES)
            it.setAppearance(ThemeSettings(mode = ReadingMode.SEPIA))
            it.requestSheetViewport(old, upperViewport = old, upperSafeHeight = 1024.0)
        }
        fixture.await { it.sheetFrame?.regions?.size == 6 && !it.sheetsLoading }
        lateinit var borrowed: SheetFrame
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            fixture.act {
                borrowed = requireNotNull(it.sheetFrame)
                it.selectSheet(1)
                assertNull(it.sheetFrame)
            }
            fixture.await { it.sheetGeometry?.sheet?.index == 1 }
            workbook.before = { port, signal ->
                if (port.sheet == 1) {
                    entered.countDown()
                    awaitRelease(release, signal)
                }
            }
            fixture.act {
                assertNull(it.sheetFrame)
                assertEquals(6L * WORKSHEET_TILE_BYTES, it.publishedSheetLedger().outsideBytes(emptyList()))
                it.requestSheetViewport(fresh)
            }
            assertTrue(entered.await(7, TimeUnit.SECONDS))
            val first = workbook.requests.first { it.sheet == 1 }
            assertEquals(1536, first.width)
            assertEquals(512, first.height)
            val standing = 12L * WORKSHEET_TILE_BYTES
            assertTrue(standing + worksheetRequiredPatchReserve(first) <= 24L * WORKSHEET_TILE_BYTES)
            assertTrue(standing + worksheetRequiredPatchReserve(fresh) > 24L * WORKSHEET_TILE_BYTES)
            fixture.act { assertNull(it.sheetFrame) }
            release.countDown()
            fixture.await { it.sheetFrame?.viewport?.sheet == 1 && it.sheetFrame?.regions?.size == 6 }
            assertTrue(borrowed.regions.none { it.bitmap.isRecycled })
        } finally { release.countDown() }
    }

    @Test(timeout = 60_000)
    fun retryWaitsForCancelledPrivateSplitPixelsAfterTheSessionHasPaused() = fixture().use { fixture ->
        val workbook = FakeWorkbook()
        val splitEntered = CountDownLatch(1)
        val releaseSplit = CountDownLatch(1)
        val pauseReturned = CountDownLatch(1)
        val successorEntered = CountDownLatch(1)
        val splitClosed = AtomicBoolean()
        val patchCount = AtomicInteger()
        val firstPrivate = AtomicReference<Bitmap>()
        val session = object : DocumentSession by workbook, NativeSheetRasterSource, NativeSheetRaster {
            override val nativeSheetRaster: NativeSheetRaster get() = this
            override fun supportsOriginalSheetCapture(settings: ThemeSettings) = false
            override fun pauseSheets() {
                workbook.pauseSheets()
                pauseReturned.countDown()
            }
            override fun renderSheetWithOriginal(viewport: SheetViewport, settings: ThemeSettings,
                signal: CancellationSignal, admitted: List<Rect>?, onOriginal: ((Bitmap, List<RasterRegion>?) -> Unit)?,
                admission: SheetRenderAdmission<*>?): Bitmap = error("Expected multi-tile patch")

            override fun renderSheetPatch(viewport: SheetViewport, settings: ThemeSettings, signal: CancellationSignal,
                crops: List<Rect>, admission: SheetRenderAdmission<*>?): WorksheetPatchPixels {
                if (patchCount.incrementAndGet() != 1) {
                    successorEntered.countDown()
                    assertTrue("The cancelled raw reply must be closed before successor allocation", splitClosed.get())
                    assertTrue("The cancelled split's private output must be recycled", firstPrivate.get().isRecycled)
                    return WorksheetPatchPixels.Full(Bitmap.createBitmap(viewport.width, viewport.height, Bitmap.Config.ARGB_8888))
                }
                return object : WorksheetPatchPixels.RawTiles {
                    override fun <T> copyTiles(consume: (List<Bitmap>) -> T): T {
                        val owned = crops.map { Bitmap.createBitmap(it.width(), it.height(), Bitmap.Config.ARGB_8888) }
                        firstPrivate.set(owned.first())
                        splitEntered.countDown()
                        try {
                            // Emulate the interval after a real split checked the
                            // cancellation signal and already allocated an output.
                            check(releaseSplit.await(8, TimeUnit.SECONDS))
                            return consume(owned)
                        } catch (failure: Throwable) {
                            owned.forEach { it.recycle() }
                            throw failure
                        }
                    }
                    override fun close() { splitClosed.set(true) }
                }
            }
        }
        fixture.open(session, fixture.file())
        val request = SheetViewport(3, 0.0, 0.0, 1.0, 1024, 512)
        try {
            fixture.act { it.requestSheetViewport(request) }
            assertTrue(splitEntered.await(6, TimeUnit.SECONDS))
            fixture.act { it.retrySheet() }
            assertTrue("The native session pause can return while split owns its pixels",
                pauseReturned.await(6, TimeUnit.SECONDS))
            fixture.act { assertNull(it.sheetFrame); assertTrue(it.sheetWorkerRunning()) }
            assertFalse(firstPrivate.get().isRecycled)
            assertFalse(splitClosed.get())
            assertFalse("No successor raster while the cancelled split still owns scratch",
                successorEntered.await(350, TimeUnit.MILLISECONDS))
            releaseSplit.countDown()
            assertTrue(successorEntered.await(6, TimeUnit.SECONDS))
            fixture.await { assertNull(it.sheetsError); it.sheetFrame?.regions?.size == 2 }
        } finally { releaseSplit.countDown() }
    }

    private fun ReaderModel.publishedSheetLedger(): WorksheetPublishedBorrowLedger =
        ReaderModel::class.java.getDeclaredField("sheetPaintBorrows").apply { isAccessible = true }
            .get(this) as WorksheetPublishedBorrowLedger

    private fun setWorksheetBudget(reader: ReaderModel, budget: Long) {
        val field = ReaderModel::class.java.getDeclaredField("sheetRegionBudget\$delegate")
        field.isAccessible = true
        field.set(reader, lazyOf(budget))
    }

    private fun isSeamPatch(port: SheetViewport): Boolean =
        kotlin.math.round(port.y * port.scale).toLong() in WORKSHEET_TILE_EDGE.toLong() until 2L * WORKSHEET_TILE_EDGE

    private fun withMountedSeam(width: Int, body: Int, runway: Int, budget: Long, cameraX: Double,
        usePaddedRequest: Boolean = true, test: (MountedSeam) -> Unit) = fixture().use { fixture ->
        val workbook = FakeWorkbook(frozenRows = 5, showHeadings = false)
        workbook.color = { port ->
            when {
                isSeamPatch(port) -> Color.MAGENTA
                port.y == 0.0 -> Color.CYAN
                else -> Color.GREEN
            }
        }
        fixture.open(workbook, fixture.file())
        fixture.act { model ->
            model.setAppearance(ThemeSettings(mode = ReadingMode.SEPIA))
            setWorksheetBudget(model, budget)
        }
        launchReaderTestActivity().use { scenario ->
            lateinit var view: NativeWorksheetView
            scenario.onActivity { activity ->
                activity.verifyTestDisplay()
                view = NativeWorksheetView(activity).apply { acceptsUpperRunway = { true }; isFocusable = false }
                activity.setContentView(view, ViewGroup.LayoutParams(width, body + runway))
                view.setLeadingRunway(runway)
            }
            try { test(MountedSeam(fixture, workbook, scenario, view, width, body, runway, cameraX, usePaddedRequest)) }
            finally { scenario.onActivity { view.release() } }
        }
    }

    private class MountedSeam(val fixture: ReaderPersistenceTest.Fixture, val workbook: FakeWorkbook,
        private val scenario: ActivityScenario<ReaderTestActivity>, private val view: NativeWorksheetView,
        private val width: Int, private val body: Int, private val runway: Int, cameraX: Double,
        private val usePaddedRequest: Boolean) {
        private val model = fixture.reader
        private val geometry = requireNotNull(model.sheetGeometry)
        private val density = view.resources.displayMetrics.density.toDouble()
        private var pose = SheetPosition(3, cameraX, 884.001, (1.00001 / density).toFloat())
        private val style = NativeWorksheetView.Style(Color.WHITE, Color.WHITE, Color.BLACK, Color.GRAY, Color.BLUE, 12f, 500)
        private val hit = NativeWorksheetView::class.java.getDeclaredMethod("cellAt",
            Float::class.javaPrimitiveType, Float::class.javaPrimitiveType).apply { isAccessible = true }
        private val presentation = NativeWorksheetView::class.java.getDeclaredMethod("presentedWorksheet")
            .apply { isAccessible = true }
        private val actions = NativeWorksheetView.Actions(allowed = { true }, position = {}, request = { _, _, _, _ -> null },
            viewport = { _, _ -> }, settled = {}, direction = {}, tap = {}, reveal = { false },
            select = { _, _, _ -> }, selection = { null }, selectionAnchor = { null }, selectionFocus = { null },
            textOpen = { false }, copy = { false }, focus = {}, layout = { _, _ -> },
            upperRegions = { model.worksheetUpperRegions() },
            preparedUpperRegions = { model.worksheetUpperRegions(allowOutgoing = false) },
            canCommitUpper = { model.canArmWorksheetUpper() })

        fun camera() = pose
        fun scale() = worksheetScale(pose.zoom, density)
        fun panBy(dx: Double) { pose = pose.copy(x = pose.x + dx) }
        fun zoomBy(factor: Float) {
            val next = pose.zoom * factor
            val focus = body / 2.0
            pose = pose.copy(zoom = next, y = pose.y + focus / scale() - focus / worksheetScale(next, density))
        }

        fun submit() = fixture.act { reader ->
            val scale = scale()
            val visible = SheetViewport(3, pose.x, pose.y, scale, width, body)
            val context = if (usePaddedRequest) WorksheetRasterSize(width.toDouble(), body.toDouble()).request(pose, scale)
                else visible
            reader.updateSheetPosition(pose)
            reader.requestSheetViewport(context, visible = visible,
                upperViewport = visible.copy(y = pose.y - runway / scale, height = body + runway),
                upperSafeHeight = body / scale)
        }

        fun warmAndArm(ordinaryCount: Int, upperCount: Int): SheetFrame {
            submit()
            awaitPrepared(upperCount)
            lateinit var frame: SheetFrame
            fixture.act {
                frame = requireNotNull(it.sheetFrame)
                assertEquals(ordinaryCount, frame.regions.size)
            }
            restartFade()
            return frame
        }

        fun awaitPrepared(count: Int) = fixture.await {
            assertNull(it.sheetsError)
            it.worksheetUpperRegions(allowOutgoing = false).let { prepared ->
                prepared.size == count && prepared.all { raster -> raster.viewport.scale == scale() }
            }
        }

        fun restartFade() = scenario.onActivity {
            bind()
            assertTrue(view.fullUpperProjectionCovered())
            view.applyUpperChromeFrame(0f, false, 0)
            view.applyUpperChromeFrame(.01f, true, 0)
            view.applyUpperChromeFrame(1f, false, 0)
        }

        private fun bind() {
            view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(body + runway, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, width, body + runway)
            view.bind(model.documentId, geometry, pose, model.sheetFrame, null, null, null,
                true, false, null, false, style, actions, showFrozenPanes = true)
            assertEquals(pose, view.currentPosition)
        }

        // Invoke the view's exact hit path used by touch at the sampled pixel.
        // The routed long-press/Copy fixture separately owns gesture delivery.
        fun assertProbe(y: Int, color: Int, lifted: Boolean, x: Int = 60, alternate: SheetPosition? = null,
            expectedPresented: SheetPosition? = null) = scenario.onActivity {
            bind()
            val sample = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            try {
                view.draw(Canvas(sample).apply { translate(-x.toFloat(), -y.toFloat()) })
                assertEquals("The painted seam probe ($x,$y)", color, sample.getPixel(0, 0))
                fun range(camera: SheetPosition): SheetCellRange {
                    val scale = worksheetScale(camera.zoom, density)
                    val rowY = (y + .5 - runway) / scale + if (lifted) camera.y else 0.0
                    return geometry.cellRange(geometry.rowAt(rowY), geometry.columnAt(camera.x + (x + .5) / scale))
                }
                val paint = presentation.invoke(view)
                val shown = paint.javaClass.getDeclaredMethod("getCamera").apply { isAccessible = true }
                    .invoke(paint) as SheetPosition
                if (alternate == null) assertEquals(expectedPresented ?: pose, shown)
                else assertTrue("Only the previous or commanded camera may appear", shown == alternate || shown == pose)
                assertEquals("The hit must match the actual painted camera", range(shown),
                    hit.invoke(view, x + .5f, y + .5f))
            } finally { sample.recycle() }
        }
    }

    private fun ReaderModel.sheetRenderTask(): Any =
        ReaderModel::class.java.getDeclaredField("sheetRendering").apply { isAccessible = true }.get(this)

    private fun ReaderModel.sheetWorkerRunning(): Boolean {
        val task = sheetRenderTask()
        return task.javaClass.getDeclaredMethod("getRunning").apply { isAccessible = true }.invoke(task) as Boolean
    }

    /** The completed task's signal is cancelled between synchronous planning and the new worker body. */
    private fun ReaderModel.requestWithSheetStartupCallback(
        request: SheetViewport, pageWake: Boolean = false, callback: () -> Unit
    ) {
        assertFalse(sheetWorkerRunning())
        val task = sheetRenderTask()
        val signal = task.javaClass.getDeclaredField("signal").apply { isAccessible = true }.get(task) as CancellationSignal
        assertFalse(signal.isCanceled)
        var called = false
        signal.setOnCancelListener {
            assertEquals(Looper.getMainLooper(), Looper.myLooper())
            assertTrue("Replacement task must be active during the callback", sheetWorkerRunning())
            called = true
            callback()
        }
        try {
            if (pageWake) requestVisibleRegions(emptyMap()) else requestSheetViewport(request)
            assertTrue("Startup must retire the previous signal synchronously", called)
        } finally {
            signal.setOnCancelListener(null)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun ReaderModel.sheetCache(): MutableMap<WorksheetTileKey, SheetRaster> =
        ReaderModel::class.java.getDeclaredField("sheetTiles").apply { isAccessible = true }.get(this)
            as MutableMap<WorksheetTileKey, SheetRaster>

    @Test fun coveredWorksheetPageWakeReusesOnePlanWithoutChangingCacheTouches() = fixture().use { fixture ->
        val session = FakeWorkbook()
        fixture.open(session, fixture.file())
        val request = SheetViewport(3, 0.0, 0.0, 1.0, 1024, 512)
        fixture.act { reader ->
            reader.setAppearance(ThemeSettings(mode = ReadingMode.ADAPTIVE))
            ReaderModel::class.java.getDeclaredField("previewSaved").apply { isAccessible = true; setBoolean(reader, true) }
            reader.requestSheetViewport(request)
        }
        fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, request) && !it.sheetWorkerRunning() }
        fixture.act { reader ->
            val frame = requireNotNull(reader.sheetFrame)
            val cache = reader.sheetCache()
            val reads = mutableListOf<WorksheetTileKey>()
            val counted = object : java.util.LinkedHashMap<WorksheetTileKey, SheetRaster>(16, .75f, true) {
                override fun get(key: WorksheetTileKey): SheetRaster? {
                    reads.add(key)
                    return super.get(key)
                }
            }
            counted.putAll(cache)
            val keys = listOf(WorksheetTileKey(3, 1.0, 0L, 0L), WorksheetTileKey(3, 1.0, 1L, 0L))
            val cacheField = ReaderModel::class.java.getDeclaredField("sheetTiles").apply { isAccessible = true }
            val regionsField = ReaderModel::class.java.getDeclaredField("sheetRegions").apply { isAccessible = true }
            val requests = session.requests.toList()
            cacheField.set(reader, counted)
            try {
                repeat(2) {
                    reads.clear()
                    // The dormant page-demand wake reaches sheet admission without a prebuilt plan.
                    reader.requestVisibleRegions(emptyMap())
                    assertEquals("Coverage and frame checks retain their exact ordered cache touches",
                        List(4) { keys }.flatten(), reads)
                    for (key in keys) {
                        val identities = java.util.IdentityHashMap<WorksheetTileKey, Boolean>()
                        reads.filter { it == key }.forEach { identities[it] = true }
                        assertEquals("One request-local plan supplies each logical tile", 1, identities.size)
                    }
                    assertEquals(keys, counted.keys.toList())
                    assertSame(frame, reader.sheetFrame)
                    assertSame(frame.regions, regionsField.get(reader))
                    assertFalse(reader.sheetsLoading)
                    assertFalse(reader.sheetWorkerRunning())
                    assertEquals(requests, session.requests.toList())
                    assertTrue(frame.regions.none { it.bitmap.isRecycled })
                }
            } finally { cacheField.set(reader, cache) }
        }
    }

    @Test fun sameGridPanReusesOnlyDescriptorsAndKeepsOrderedCacheTouches() = fixture().use { fixture ->
        val session = FakeWorkbook()
        fixture.open(session, fixture.file())
        val first = SheetViewport(3, 32.0, 0.0, 1.0, 768, 512)
        val moved = first.copy(x = 80.0)
        val snapshot = ReaderModel::class.java.getDeclaredMethod("snapshotSheetDemand").apply { isAccessible = true }
        fixture.act { reader ->
            reader.setAppearance(ThemeSettings(mode = ReadingMode.ADAPTIVE))
            ReaderModel::class.java.getDeclaredField("previewSaved").apply { isAccessible = true; setBoolean(reader, true) }
            reader.requestSheetViewport(first)
        }
        fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, first) && !it.sheetWorkerRunning() }
        fixture.act { reader ->
            val oldDemand = requireNotNull(snapshot.invoke(reader))
            val request = oldDemand.javaClass.getDeclaredField("request").apply { isAccessible = true }
            val visible = oldDemand.javaClass.getDeclaredField("visible").apply { isAccessible = true }
            val visibleFor = ReaderModel::class.java.getDeclaredMethod("visibleFor", oldDemand.javaClass,
                SheetViewport::class.java, ThemeSettings::class.java).apply { isAccessible = true }
            val appearance = oldDemand.javaClass.getDeclaredField("appearance").apply { isAccessible = true }.get(oldDemand)
            val frame = requireNotNull(reader.sheetFrame)
            val calls = session.requests.toList()
            val cache = reader.sheetCache()
            val reads = mutableListOf<WorksheetTileKey>()
            val counted = object : java.util.LinkedHashMap<WorksheetTileKey, SheetRaster>(16, .75f, true) {
                override fun get(key: WorksheetTileKey): SheetRaster? {
                    reads.add(key)
                    return super.get(key)
                }
            }
            cache.entries.reversed().forEach { (key, raster) -> counted[key] = raster }
            val keys = listOf(WorksheetTileKey(3, 1.0, 0L, 0L), WorksheetTileKey(3, 1.0, 1L, 0L))
            val cacheField = ReaderModel::class.java.getDeclaredField("sheetTiles").apply { isAccessible = true }
            cacheField.set(reader, counted)
            try {
                assertSame(frame, reader.requestSheetViewport(moved))
                assertEquals("Frame refresh, missing check and satisfied frame refresh still read every tile",
                    List(3) { keys }.flatten(), reads)
                assertEquals(keys, counted.keys.toList())
                val newDemand = requireNotNull(snapshot.invoke(reader))
                assertNotSame(oldDemand, newDemand)
                assertEquals(first, request.get(oldDemand))
                assertEquals(moved, request.get(newDemand))
                assertSame(visible.get(oldDemand), visible.get(newDemand))
                assertNull(visibleFor.invoke(reader, oldDemand, moved, appearance))
                assertNull("The old demand fails even when checked against its own exact viewport",
                    visibleFor.invoke(reader, oldDemand, first, appearance))
                assertSame(visible.get(newDemand), visibleFor.invoke(reader, newDemand, moved, appearance))
                assertEquals(calls, session.requests.toList())
                assertFalse(reader.sheetsLoading)
                assertFalse(reader.sheetWorkerRunning())
                assertTrue(frame.regions.none { it.bitmap.isRecycled })
            } finally { cacheField.set(reader, cache) }
        }
    }

    @Test fun frozenSnapshotBypassesAndRetiresTheUnfrozenVisibleMemo() = fixture().use { fixture ->
        fixture.open(FakeWorkbook(frozenRows = 2, frozenColumns = 1), fixture.file())
        val request = SheetViewport(3, 512.0, 976.0, 1.0, 512, 512)
        val snapshot = ReaderModel::class.java.getDeclaredMethod("snapshotSheetDemand").apply { isAccessible = true }
        fun ReaderModel.visibleTiles(): Any {
            val demand = requireNotNull(snapshot.invoke(this))
            return requireNotNull(demand.javaClass.getDeclaredField("visible")
                .apply { isAccessible = true }.get(demand))
        }

        fixture.act { reader ->
            reader.toggleFrozenPanes()
            reader.requestSheetViewport(request, safePaneHeight = 80.0)
        }
        fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, request) && !it.sheetWorkerRunning() }
        fixture.act { reader ->
            val ordinary = reader.visibleTiles()
            val geometry = requireNotNull(reader.sheetGeometry)
            reader.toggleFrozenPanes()
            val frozen = reader.visibleTiles()
            val capped = planFrozenWorksheetTiles(geometry, request, safePaneHeight = 80.0).visible
            val uncapped = planFrozenWorksheetTiles(geometry, request, safePaneHeight = null).visible
            assertNotEquals("The safe seam must change this fixture's tile descriptors", uncapped, capped)
            assertEquals(capped, frozen)
            assertNotEquals(ordinary, frozen)
            assertNotSame(frozen, reader.visibleTiles())

            reader.toggleFrozenPanes()
            val restored = reader.visibleTiles()
            assertEquals(ordinary, restored)
            assertNotSame(ordinary, restored)
            assertSame(restored, reader.visibleTiles())
        }
    }

    @Test fun frozenFringeRejectsARealSnapshotFromThePreviousZoom() = fixture().use { fixture ->
        val session = FakeWorkbook(frozenRows = 2, frozenColumns = 1)
        fixture.open(session, fixture.file())
        val first = SheetViewport(3, 256.0, 256.0, 1.0, 512, 512)
        val zoomed = first.copy(scale = 2.0)
        val snapshot = ReaderModel::class.java.getDeclaredMethod("snapshotSheetDemand").apply { isAccessible = true }
        val demandClass = ReaderModel::class.java.declaredClasses.single { it.simpleName == "SheetDemandPlan" }
        val fringe = ReaderModel::class.java.getDeclaredMethod("sheetFringe", SheetViewport::class.java,
            Long::class.javaPrimitiveType, demandClass).apply { isAccessible = true }
        lateinit var oldDemand: Any
        fixture.act { reader ->
            reader.setAppearance(ThemeSettings(mode = ReadingMode.ADAPTIVE))
            ReaderModel::class.java.getDeclaredField("previewSaved").apply { isAccessible = true; setBoolean(reader, true) }
            reader.requestSheetViewport(first, safePaneHeight = 80.0)
        }
        fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, first) && !it.sheetWorkerRunning() }
        fixture.act { reader ->
            oldDemand = requireNotNull(snapshot.invoke(reader))
            reader.requestSheetViewport(zoomed, safePaneHeight = 80.0)
        }
        fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, zoomed) && !it.sheetWorkerRunning() }
        fixture.act { reader ->
            val geometry = requireNotNull(reader.sheetGeometry)
            assertTrue(reader.showFrozenPanes)
            val currentDemand = requireNotNull(snapshot.invoke(reader))
            val cacheField = ReaderModel::class.java.getDeclaredField("sheetTiles").apply { isAccessible = true }
            val cache = reader.sheetCache()
            val frame = requireNotNull(reader.sheetFrame)
            val calls = session.requests.toList()
            val dx = ReaderModel::class.java.getDeclaredField("sheetMotionX").apply { isAccessible = true }.getDouble(reader)
            val dy = ReaderModel::class.java.getDeclaredField("sheetMotionY").apply { isAccessible = true }.getDouble(reader)
            val budget = 3 * WORKSHEET_TILE_BYTES
            // Isolate fringe selection from incidental worker prefetch cache contents.
            // Borrowed cache/images are restored; this does not admit or run another worker.
            cacheField.set(reader, java.util.LinkedHashMap<WorksheetTileKey, SheetRaster>(16, .75f, true))
            try {
                val fresh = planFrozenWorksheetTiles(geometry, zoomed, 80.0, dx, dy, budget)
                val oldVisible = planFrozenWorksheetTiles(geometry, first, 80.0).visible
                assertEquals(oldVisible, demandClass.getDeclaredField("visible").apply { isAccessible = true }.get(oldDemand))
                val rawRing = planWorksheetTiles(zoomed, geometry.sheet.width, geometry.sheet.height,
                    dx, dy, budget).fringe
                val unsafe = rawRing.filter { tile -> oldVisible.none { it.key == tile.key } }
                assertTrue("Old-scale exclusion must be observably wrong for this fixture", unsafe != fresh.fringe)
                assertEquals("Absent snapshot follows fresh planning", fresh.fringe, fringe.invoke(reader, zoomed, budget, null))
                assertEquals("A real stale snapshot must be rejected at the fringe boundary", fresh.fringe,
                    fringe.invoke(reader, zoomed, budget, oldDemand))
                assertEquals("A current snapshot preserves the same ordered descriptors", fresh.fringe,
                    fringe.invoke(reader, zoomed, budget, currentDemand))
                assertSame(frame, reader.sheetFrame)
                assertEquals(calls, session.requests.toList())
                assertTrue(frame.regions.none { it.bitmap.isRecycled })
            } finally { cacheField.set(reader, cache) }
            assertSame(cache, reader.sheetCache())
        }
    }

    @Test fun worksheetPageWakeDiscardsPreparedDemandAfterStartupRedirect() = fixture().use { fixture ->
        val session = FakeWorkbook()
        fixture.open(session, fixture.file())
        val first = SheetViewport(3, 0.0, 0.0, 1.0, 1024, 512)
        val redirected = first.copy(x = 2048.0, width = 512)
        fixture.act { reader ->
            reader.setAppearance(ThemeSettings(mode = ReadingMode.ADAPTIVE))
            ReaderModel::class.java.getDeclaredField("previewSaved").apply { isAccessible = true; setBoolean(reader, true) }
            reader.requestSheetViewport(first)
        }
        fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, first) && !it.sheetWorkerRunning() }
        lateinit var borrowed: SheetFrame
        fixture.act { reader ->
            borrowed = requireNotNull(reader.sheetFrame)
            val removed = requireNotNull(reader.sheetCache().remove(WorksheetTileKey(3, 1.0, 1L, 0L)))
            assertSame(borrowed.regions[1].bitmap, removed.bitmap)
            session.color = { Color.CYAN }
            reader.requestWithSheetStartupCallback(first, pageWake = true) {
                reader.requestSheetViewport(redirected)
            }
        }
        fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, redirected) && !it.sheetWorkerRunning() }
        assertEquals("The retired viewport must not render its missing tile after startup redirects it",
            listOf(first, redirected), session.requests.toList())
        fixture.act { reader ->
            val ready = requireNotNull(reader.sheetFrame)
            assertEquals(redirected, ready.viewport)
            assertEquals(Color.CYAN, ready.bitmap.getPixel(32, 32))
            assertFalse(reader.sheetsLoading)
            assertTrue(borrowed.regions.none { it.bitmap.isRecycled })
        }
        assertEquals(1, session.maximumActive.get())
    }

    @Test fun wrappedNativeWorksheetCapturesOriginalCoverWithoutAnotherRender() = fixture().use { fixture ->
        val session = NativeWorkbook()
        val file = fixture.file()
        fixture.open(fixture.owned(session), file)
        val request = SheetViewport(3, 0.0, 0.0, 1.0, 512, 512)
        fixture.act { reader ->
            reader.setAppearance(ThemeSettings(mode = ReadingMode.ADAPTIVE))
            reader.requestSheetViewport(request)
        }
        fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, request) && !it.sheetWorkerRunning() }
        fixture.act { reader ->
            assertEquals(Color.GREEN, requireNotNull(reader.sheetFrame).bitmap.getPixel(32, 32))
            assertTrue(ReaderModel::class.java.getDeclaredField("previewSaved").apply { isAccessible = true }.getBoolean(reader))
            assertNull(ReaderModel::class.java.getDeclaredField("sheetCoverWake").apply { isAccessible = true }.get(reader))
        }
        val call = session.calls.single()
        assertEquals(request, call.viewport)
        assertEquals(listOf(Rect(0, 0, 512, 512)), call.admitted)
        assertTrue(requireNotNull(call.admission).isRequired)
        assertTrue(call.hasOriginalCallback)
        assertEquals(1, session.originalCallbacks.get())
        assertEquals(0, session.genericCalls.get())
        assertEquals(0, session.delegate.printInfoCalls.get())

        // This separate owner drains after the model's accepted save on the shared preview worker.
        val completed = CountDownLatch(1)
        DocumentPreviews({ File(fixture.context.cacheDir, "worksheet-preview-barrier") }) { _, image, _ ->
            image.recycle(); completed.countDown()
        }.use { barrier ->
            barrier.saveText(DocumentPreviews.key("a".repeat(64), "text/plain"), "Worksheet preview barrier")
            assertTrue("Preview writer drained", completed.await(5, TimeUnit.SECONDS))
        }
        val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString()
        val cached = requireNotNull(DocumentPreviews.readCached(File(File(fixture.context.cacheDir, DocumentPreviews.RECENT_CACHE_DIRECTORY), "${DocumentPreviews.key(hash, session.info.mimeType)}.png")))
        try {
            assertEquals("Cover retains pre-theme pixels", Color.CYAN, cached.image.getPixel(cached.image.width / 2, cached.image.height / 2))
            assertEquals(session.regions, cached.regions)
        } finally { cached.recycle() }
        assertEquals("Capturing the cover must not start a second sheet render", 1, session.calls.size)
    }


    @Test fun coldOriginalWorksheetPublishesWhileOwnedCoverConversionIsBlocked() = fixture().use { fixture ->
        val session = CoverLifetimeWorkbook()
        val file = fixture.file()
        val sourceBytes = file.readBytes()
        fixture.open(fixture.owned(session), file)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val conversions = AtomicInteger()
        val request = SheetViewport(3, 0.0, 0.0, 1.0, 1024, 512)
        try {
            fixture.act { reader ->
                reader.installCoverConverter { original, regions, signal ->
                    assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
                    assertFalse(original.isRecycled)
                    conversions.incrementAndGet()
                    entered.countDown()
                    awaitRelease(release, signal)
                    DocumentPreviews.sheetRasterCover(original, regions, signal)
                }
                reader.setAppearance(ThemeSettings(mode = ReadingMode.ORIGINAL))
                reader.requestSheetViewport(request)
            }
            assertTrue("Cover conversion entered", entered.await(5, TimeUnit.SECONDS))
            fixture.act { reader ->
                assertNull(reader.sheetsError)
                assertTrue("Real model published the first complete frame before conversion finishes", covers(reader.sheetFrame, request))
                val frame = requireNotNull(reader.sheetFrame)
                assertEquals(2, frame.regions.size)
                val original = requireNotNull(session.image)
                assertFalse(original.isRecycled)
                assertTrue(frame.regions.none { it.bitmap === original || it.bitmap.isRecycled })
                val tiles = frame.regions.sortedBy { it.viewport.x }
                assertEquals(Color.CYAN, tiles.first().bitmap.getPixel(32, 32))
                assertEquals(Color.RED, tiles.last().bitmap.getPixel(32, 32))
                assertTrue(reader.sheetWorkerRunning())
                assertFalse(reader.coverWasSaved())
            }
        } finally { release.countDown() }
        fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, request) && !it.sheetWorkerRunning() }
        fixture.drainCoverWrites()
        val cached = requireNotNull(DocumentPreviews.readCached(fixture.coverFile(file, session)))
        try {
            assertEquals(Color.CYAN, cached.image.getPixel(cached.image.width / 4, cached.image.height / 2))
            assertEquals(Color.RED, cached.image.getPixel(cached.image.width * 3 / 4, cached.image.height / 2))
            assertEquals("Snapshot survives callback metadata reuse", session.originalRegions, cached.regions)
        } finally { cached.recycle() }
        assertEquals(1, conversions.get())
        assertEquals("No second Original raster", 1, session.renders.get())
        assertEquals(0, session.genericCalls.get())
        assertTrue("Private full patch released after cover", requireNotNull(session.image).isRecycled)
        fixture.act { reader ->
            assertTrue(reader.coverWasSaved())
            assertTrue(requireNotNull(reader.sheetFrame).regions.none { it.bitmap.isRecycled })
        }
        assertArrayEquals(sourceBytes, file.readBytes())
    }

    @Test fun borrowedOriginalCoverStillCapturesBeforeItsPixelsAreReused() {
      for (separate in listOf(false, true)) fixture().use { fixture ->
        val session = CoverLifetimeWorkbook(callbackOnly = true, separateBorrow = separate)
        val file = fixture.file()
        fixture.open(fixture.owned(session), file)
        val request = SheetViewport(3, 0.0, 0.0, 1.0, 1024, 512)
        val conversions = AtomicInteger()
        fixture.act { reader ->
            reader.installCoverConverter { original, regions, signal ->
                assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
                assertFalse("Borrow is still active", session.callbackReturned.get())
                conversions.incrementAndGet()
                DocumentPreviews.sheetRasterCover(original, regions, signal)
            }
            reader.setAppearance(ThemeSettings(mode = ReadingMode.ORIGINAL))
            reader.requestSheetViewport(request)
        }
        fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, request) && !it.sheetWorkerRunning() }
        fixture.drainCoverWrites()
        val cached = requireNotNull(DocumentPreviews.readCached(fixture.coverFile(file, session)))
        try {
            assertEquals(Color.CYAN, cached.image.getPixel(cached.image.width / 4, cached.image.height / 2))
            assertEquals(Color.RED, cached.image.getPixel(cached.image.width * 3 / 4, cached.image.height / 2))
            assertEquals(session.originalRegions, cached.regions)
        } finally { cached.recycle() }
        fixture.act { reader ->
            assertTrue(requireNotNull(reader.sheetFrame).regions.all { it.bitmap.getPixel(32, 32) == Color.GREEN })
        }
        assertEquals(1, conversions.get())
        assertEquals(1, session.renders.get())
        assertEquals(0, session.genericCalls.get())
        if (separate) assertTrue("Transient callback bitmap was recycled before render returned", requireNotNull(session.image).isRecycled)
      }
    }

    @Test fun cancelledOrReplacedOwnedCoverReleasesPrivatePixelsWithoutSavingStalePreview() {
        for (replace in listOf(false, true)) fixture().use { fixture ->
            val session = CoverLifetimeWorkbook()
            val file = fixture.file()
            val sourceBytes = file.readBytes()
            fixture.open(fixture.owned(session), file)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val allocated = CopyOnWriteArrayList<Bitmap>()
            val conversionSignals = CopyOnWriteArrayList<CancellationSignal>()
            val request = SheetViewport(3, 0.0, 0.0, 1.0, 1024, 512)
            lateinit var published: SheetFrame
            var oldIdentity = 0L
            val replacement = if (replace) fixture.file("replacement.xlsx") else null
            val replacementBytes = replacement?.readBytes()
            try {
                fixture.act { reader ->
                    oldIdentity = reader.documentId
                    reader.installCoverConverter { original, regions, signal ->
                        assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
                        conversionSignals += signal
                        entered.countDown()
                        // Deliberately finish after cancellation: exercise prompt-resume cleanup
                        // even when a converter does not cooperate until it returns its allocation.
                        assertTrue("Test releases converter", release.await(5, TimeUnit.SECONDS))
                        assertFalse("Ownership spans the outstanding conversion", original.isRecycled)
                        DocumentPreviews.sheetRasterCover(original, regions, CancellationSignal()).also { allocated += it.image }
                    }
                    reader.setAppearance(ThemeSettings(mode = ReadingMode.ORIGINAL))
                    reader.requestSheetViewport(request)
                }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                fixture.act { reader ->
                    assertTrue(covers(reader.sheetFrame, request))
                    published = requireNotNull(reader.sheetFrame)
                    if (!replace) reader.setAppVisible(false)
                }
                if (replace) {
                    val nextFile = requireNotNull(replacement)
                    val nextHash = MessageDigest.getInstance("SHA-256").digest(requireNotNull(replacementBytes)).toHexString()
                    val nextSession = FakeWorkbook()
                    fixture.act { reader ->
                        reader.openPreparedDocument(Uri.fromFile(nextFile)) { _, signal ->
                            signal.throwIfCanceled()
                            PreparedDocument(nextHash, nextFile.length(), nextFile.name, nextSession.info.mimeType,
                                nextSession, Uri.fromFile(nextFile), null)
                        }
                        assertNotEquals(oldIdentity, reader.documentId)
                    }
                }
                assertTrue("Normal owner path cancels the converter's signal", conversionSignals.single().isCanceled)
                assertFalse("Cancellation cannot recycle an image still read by IO", requireNotNull(session.image).isRecycled)
                assertFalse("Outstanding worker retains the old session", session.closed.get())
            } finally { release.countDown() }
            fixture.await { requireNotNull(session.image).isRecycled && allocated.size == 1 && allocated.single().isRecycled &&
                (!replace || session.closed.get()) }
            if (replace) fixture.await { !it.loading && it.sheetMode && it.sheetGeometry != null }
            fixture.drainCoverWrites()
            assertFalse("Old document cover was not queued after retirement", fixture.coverFile(file, session).exists())
            assertTrue("Already published tiles were not recycled with the private source", published.regions.none { it.bitmap.isRecycled })
            assertEquals(1, session.renders.get())
            assertEquals(0, session.genericCalls.get())
            assertArrayEquals(sourceBytes, file.readBytes())
            if (replacement != null) assertArrayEquals(requireNotNull(replacementBytes), replacement.readBytes())
        }
    }

    @Test fun retiredWorksheetCoverCannotAdmitAfterOffMainCachePreparation() {
        for (retirement in listOf("sheet", "pause", "document", "closedCache")) fixture().use { fixture ->
            val session = CoverLifetimeWorkbook()
            val file = fixture.file()
            val originalBytes = file.readBytes()
            fixture.open(fixture.owned(session), file)
            val prepared = CopyOnWriteArrayList<DocumentPreviews.PreparedPage>()
            val converterSignals = CopyOnWriteArrayList<CancellationSignal>()
            val converted = CopyOnWriteArrayList<Bitmap>()
            val copied = CountDownLatch(1)
            val release = CountDownLatch(1)
            val request = SheetViewport(3, 0.0, 0.0, 1.0, 1024, 512)
            var oldIdentity = 0L
            lateinit var published: SheetFrame
            val replacement = if (retirement == "document") fixture.file("admission-replacement.xlsx") else null
            val replacementBytes = replacement?.readBytes()
            try {
                fixture.act { reader ->
                    oldIdentity = reader.documentId
                    reader.installCoverConverter { original, regions, signal ->
                        converterSignals += signal
                        DocumentPreviews.sheetRasterCover(original, regions, signal).also { converted += it.image }
                    }
                    reader.installCoverPreparation { cache, key, cover, fonts ->
                        assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
                        val value = requireNotNull(cache.preparePage(key, cover.image, Color.TRANSPARENT,
                            cover.regions, fontDependency = fonts))
                        var returned = false
                        try {
                            prepared += value
                            if (retirement == "closedCache") cache.close()
                            copied.countDown() // Conversion AND the early Main owner check are already behind us.
                            assertTrue("Release the final-admission race", release.await(5, TimeUnit.SECONDS))
                            returned = true
                            value
                        } finally { if (!returned) value.close() }
                    }
                    reader.setAppearance(ThemeSettings(mode = ReadingMode.ORIGINAL))
                    reader.requestSheetViewport(request)
                }
                assertTrue(copied.await(5, TimeUnit.SECONDS))
                fixture.act { reader ->
                    assertTrue("First frame is visible before cache admission", covers(reader.sheetFrame, request))
                    published = requireNotNull(reader.sheetFrame)
                    assertFalse("Preparation is not a successful save", reader.coverWasSaved())
                    when (retirement) {
                        "sheet" -> reader.selectSheet(1)
                        "pause" -> reader.setAppVisible(false)
                        "document" -> {
                            val nextFile = requireNotNull(replacement)
                            val nextHash = MessageDigest.getInstance("SHA-256").digest(requireNotNull(replacementBytes)).toHexString()
                            val nextSession = FakeWorkbook()
                            reader.openPreparedDocument(Uri.fromFile(nextFile)) { _, signal ->
                                signal.throwIfCanceled()
                                PreparedDocument(nextHash, nextFile.length(), nextFile.name, nextSession.info.mimeType,
                                    nextSession, Uri.fromFile(nextFile), null)
                            }
                            assertNotEquals(oldIdentity, reader.documentId)
                        }
                    }
                    assertFalse(reader.coverWasSaved())
                }
                if (retirement == "sheet") assertFalse("Sheet revision retires this owner without cancelling the signal",
                    converterSignals.single().isCanceled)
                if (retirement == "pause" || retirement == "document") assertTrue(converterSignals.single().isCanceled)
                assertFalse("Private Original remains owned through preparation", requireNotNull(session.image).isRecycled)
                assertFalse("Lease cannot close before preparation returns", session.closed.get())
            } finally { release.countDown() }
            fixture.await { requireNotNull(session.image).isRecycled && converted.single().isRecycled &&
                (retirement != "document" || session.closed.get()) }
            fixture.await { !it.sheetWorkerRunning() }
            if (retirement == "sheet") fixture.await { it.sheetGeometry?.sheet?.index == 1 }
            if (retirement == "document") fixture.await { !it.loading && it.sheetMode && it.sheetGeometry != null }
            fixture.act { assertFalse("Refusal must not mark a cover saved", it.coverWasSaved()) }
            fixture.drainCoverWrites()
            assertFalse("Retired preparation never reached the preview writer", fixture.coverFile(file, session).exists())
            assertFalse("Rejected/closed preparation cannot be reused", prepared.single().admit({ true }))
            assertTrue(published.regions.none { it.bitmap.isRecycled })
            assertEquals("No extra Original raster to repair the race", 1, session.renders.get())
            assertEquals(0, session.genericCalls.get())
            assertArrayEquals(originalBytes, file.readBytes())
            if (replacement != null) assertArrayEquals(requireNotNull(replacementBytes), replacement.readBytes())
        }
    }

    @Test fun coveredSemanticWorksheetMotionWakesAndReplansBeforeOriginalCover() = fixture().use { fixture ->
        val session = NativeWorkbook(inlineOriginal = false)
        val file = fixture.file()
        val source = file.readBytes()
        fixture.open(fixture.owned(session), file)
        val delay = ReaderModel::class.java.getDeclaredField("sheetCoverDelay").apply { isAccessible = true }
        val wake = ReaderModel::class.java.getDeclaredField("sheetCoverWake").apply { isAccessible = true }
        val saved = ReaderModel::class.java.getDeclaredField("previewSaved").apply { isAccessible = true }
        val budget = ReaderModel::class.java.getDeclaredField("sheetRegionBudget\$delegate").apply { isAccessible = true }
        val request = SheetViewport(3, 512.0, 0.0, 1.0, 512, 512)
        fixture.act { reader ->
            reader.setAppearance(ThemeSettings(mode = ReadingMode.ADAPTIVE))
            budget.set(reader, lazyOf(5L * WORKSHEET_TILE_BYTES)) // Three buffers + visible tile + one spare tile.
            delay.setLong(reader, 60_000L) // Scheduling gate, not a timing or speed oracle.
            reader.requestSheetViewport(request)
        }
        fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, request) && wake.get(it) != null }
        assertEquals(listOf(request), session.calls.map { it.viewport })
        assertEquals(0, session.genericCalls.get())
        lateinit var firstWait: CompletableDeferred<Unit>
        lateinit var borrowed: SheetFrame
        fixture.act { reader ->
            @Suppress("UNCHECKED_CAST")
            firstWait = requireNotNull(wake.get(reader)) as CompletableDeferred<Unit>
            borrowed = requireNotNull(reader.sheetFrame)
            reader.requestSheetViewport(request, motionX = 1.0) // Same cached viewport; pendingSheet stays null.
            assertTrue("Covered motion must wake the optional wait", firstWait.isCompleted)
            assertFalse(reader.sheetsLoading)
        }
        fixture.await { reader ->
            assertNull(reader.sheetsError)
            session.calls.size > 1 && wake.get(reader) != null && wake.get(reader) !== firstWait
        }
        val readyCalls = session.calls.toList()
        assertEquals("Required viewport is not repeated", 1, readyCalls.count { requireNotNull(it.admission).isRequired })
        assertTrue("New bounded directional work precedes ORIGINAL", readyCalls.drop(1).all {
            !requireNotNull(it.admission).isRequired && it.viewport.x > request.x
        })
        assertTrue(readyCalls.all { !it.hasOriginalCallback })
        assertEquals("The old wait must replan before admitting the cover", 0, session.genericCalls.get())
        fixture.act { reader ->
            @Suppress("UNCHECKED_CAST")
            val waiting = requireNotNull(wake.get(reader)) as CompletableDeferred<Unit>
            repeat(2) { reader.requestSheetViewport(request, motionX = 1.0) }
            assertSame("Duplicate covered demand does not end the quiet interval", waiting, wake.get(reader))
            assertFalse(waiting.isCompleted)
            assertTrue(borrowed.regions.none { it.bitmap.isRecycled })
            waiting.complete(Unit)
        }
        fixture.await { assertNull(it.sheetsError); saved.getBoolean(it) && !it.sheetWorkerRunning() }
        assertEquals("Finite fringe leaves one eventual genuine ORIGINAL cover", 1, session.genericCalls.get())
        assertEquals(readyCalls, session.calls.toList())
        assertEquals(0, session.originalCallbacks.get())
        fixture.act { reader ->
            assertTrue(covers(reader.sheetFrame, request))
            assertTrue(borrowed.regions.none { it.bitmap.isRecycled })
            assertTrue(requireNotNull(reader.sheetFrame).regions.none { it.bitmap.isRecycled })
        }
        assertArrayEquals(source, file.readBytes())
    }

    @Test fun semanticNativeWorksheetDefersOriginalCoverUntilReadyAndYieldsToNewDemand() = fixture().use { fixture ->
        val session = NativeWorkbook(inlineOriginal = false)
        val file = fixture.file()
        val beforeHash = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString()
        fixture.open(fixture.owned(session), file)
        val delay = ReaderModel::class.java.getDeclaredField("sheetCoverDelay").apply { isAccessible = true }
        val wake = ReaderModel::class.java.getDeclaredField("sheetCoverWake").apply { isAccessible = true }
        val saved = ReaderModel::class.java.getDeclaredField("previewSaved").apply { isAccessible = true }
        val first = SheetViewport(3, 512.0, 0.0, 1.0, 512, 512)
        val next = first.copy(x = 2048.0)
        fixture.act {
            it.setAppearance(ThemeSettings(mode = ReadingMode.ADAPTIVE))
            delay.setLong(it, 60_000L) // Scheduler gate, not a latency claim.
            it.requestSheetViewport(first, motionX = 1.0)
        }
        fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, first) && wake.get(it) != null }
        val firstCalls = session.calls.toList()
        assertTrue(firstCalls.isNotEmpty())
        assertTrue("Bounded adjacent work precedes the optional cover", firstCalls.any { it.viewport.x > first.x })
        assertTrue(firstCalls.none { it.hasOriginalCallback })
        assertEquals("No extra ORIGINAL render during visible/adjacent work", 0, session.genericCalls.get())
        fixture.act { assertFalse(saved.getBoolean(it)); it.requestSheetViewport(next) }
        fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, next) && wake.get(it) != null }
        assertEquals("New visible demand wakes the cover wait", 0, session.genericCalls.get())
        val readyCalls = session.calls.toList()
        assertTrue(readyCalls.size > firstCalls.size)
        fixture.act {
            @Suppress("UNCHECKED_CAST")
            val waiting = requireNotNull(wake.get(it)) as CompletableDeferred<Unit>
            waiting.complete(Unit) // End only the existing optional quiet interval.
        }
        fixture.await { assertNull(it.sheetsError); !it.sheetWorkerRunning() && saved.getBoolean(it) }
        assertEquals("One genuine deferred ORIGINAL request", 1, session.genericCalls.get())
        assertEquals("Cover does not repeat the themed visible pass", readyCalls, session.calls.toList())
        assertEquals(0, session.originalCallbacks.get())
        val completed = CountDownLatch(1)
        DocumentPreviews({ File(fixture.context.cacheDir, "semantic-worksheet-preview-barrier") }) { _, image, _ ->
            image.recycle(); completed.countDown()
        }.use { barrier ->
            barrier.saveText(DocumentPreviews.key("b".repeat(64), "text/plain"), "Worksheet preview barrier")
            assertTrue("Preview writer drained", completed.await(5, TimeUnit.SECONDS))
        }
        val cached = requireNotNull(DocumentPreviews.readCached(File(File(fixture.context.cacheDir,
            DocumentPreviews.RECENT_CACHE_DIRECTORY), "${DocumentPreviews.key(beforeHash, session.info.mimeType)}.png")))
        try {
            assertEquals("Deferred cover contains ORIGINAL rather than green semantic pixels", Color.MAGENTA,
                cached.image.getPixel(cached.image.width / 2, cached.image.height / 2))
        } finally { cached.recycle() }
        assertEquals(beforeHash, MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString())
    }

    @Test fun cancellingAnInFlightWorksheetCoverKeepsCoveredPinchOnItsRetainedFrame() = fixture().use { fixture ->
        val native = NativeWorkbook(inlineOriginal = false)
        val coverEntered = CountDownLatch(1)
        val coverExited = CountDownLatch(1)
        val releaseCover = CountDownLatch(1)
        val coverCancelled = AtomicBoolean()
        val session = object : DocumentSession by native, NativeSheetRasterSource {
            override val nativeSheetRaster: NativeSheetRaster get() = native

            override fun renderSheet(viewport: SheetViewport, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
                if (settings.mode == ReadingMode.ORIGINAL && coverEntered.count != 0L) {
                    coverEntered.countDown()
                    try {
                        awaitRelease(releaseCover, signal)
                    } finally {
                        coverCancelled.set(signal.isCanceled)
                        coverExited.countDown()
                    }
                }
                return native.renderSheet(viewport, settings, signal)
            }
        }
        try {
            fixture.open(fixture.owned(session), fixture.file())
            val delay = ReaderModel::class.java.getDeclaredField("sheetCoverDelay").apply { isAccessible = true }
            val wake = ReaderModel::class.java.getDeclaredField("sheetCoverWake").apply { isAccessible = true }
            val first = SheetViewport(3, 0.0, 0.0, 1.0, 512, 512)
            val middle = first.copy(scale = 2.0)
            val latest = first.copy(scale = 3.0)
            fixture.act {
                it.setAppearance(ThemeSettings(ReadingMode.ADAPTIVE))
                delay.setLong(it, 60_000L)
                it.requestSheetViewport(first)
            }
            fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, first) && wake.get(it) != null }
            lateinit var retained: SheetFrame
            fixture.act {
                retained = requireNotNull(it.sheetFrame)
                @Suppress("UNCHECKED_CAST")
                (requireNotNull(wake.get(it)) as CompletableDeferred<Unit>).complete(Unit)
            }
            assertTrue("The optional cover must be rendering before the pinch", coverEntered.await(5, TimeUnit.SECONDS))
            fixture.act {
                for (request in listOf(middle, latest)) {
                    assertTrue(worksheetRetainedRegionsCover(request, retained.regions.size) { index ->
                        retained.regions[index].viewport
                    })
                }
                it.setSheetZooming(true)
                it.requestSheetViewport(middle)
                assertFalse("Cancelling the cover must leave covered pinch refinement deferred", it.sheetWorkerRunning())
                it.requestSheetViewport(latest)
                assertFalse("Another covered sample must still defer", it.sheetWorkerRunning())
                assertSame(retained, it.sheetFrame)
                assertTrue(retained.regions.none { raster -> raster.bitmap.isRecycled })
            }
            assertTrue("The obsolete cover must leave its worker", coverExited.await(5, TimeUnit.SECONDS))
            assertTrue("Visible demand must still cancel the cover", coverCancelled.get())
            assertEquals(listOf(first), native.calls.map { it.viewport })
            fixture.act { it.setSheetZooming(false) } // End alone must wake the latest scale.
            fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, latest) }
            assertEquals(listOf(first, latest), native.calls.map { it.viewport })
        } finally {
            releaseCover.countDown()
        }
    }

    @Test fun wrappedNativeWorksheetRejectsSupersededFringeWithoutCancellingWorker() = fixture().use { fixture ->
        val session = NativeWorkbook()
        fixture.open(fixture.owned(session), fixture.file())
        val first = SheetViewport(3, 512.0, 0.0, 1.0, 512, 512)
        val fringe = first.copy(x = 1024.0)
        val jump = first.copy(x = 2048.0)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        session.before = { request, signal ->
            if (request == fringe) { entered.countDown(); awaitRelease(release, signal) }
        }
        try {
            fixture.act { reader ->
                reader.setAppearance(ThemeSettings(mode = ReadingMode.ADAPTIVE))
                ReaderModel::class.java.getDeclaredField("previewSaved").apply { isAccessible = true; setBoolean(reader, true) }
                ReaderModel::class.java.getDeclaredField("sheetRegionBudget\$delegate").apply {
                    isAccessible = true; set(reader, lazyOf(5L * first.width * first.height * 4L))
                }
                reader.requestSheetViewport(first, motionX = 1.0)
            }
            assertTrue("Directional fringe entered the retained native worker", entered.await(5, TimeUnit.SECONDS))
            assertNotNull(session.calls.last().admission)
            fixture.act { it.requestSheetViewport(jump) }
            release.countDown()
            fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, jump) && !it.sheetWorkerRunning() }
            val calls = session.calls.toList()
            assertEquals(listOf(first, fringe, jump), calls.map { it.viewport })
            assertTrue(requireNotNull(calls[0].admission).isRequired)
            assertFalse(requireNotNull(calls[1].admission).isRequired)
            assertTrue(requireNotNull(calls[2].admission).isRequired)
            assertTrue("Superseded decoded original was released before theming", calls[1].original.isRecycled)
            assertEquals(2, session.themed.get())
            assertEquals(0, session.originalCallbacks.get())
            assertTrue(calls.none { it.hasOriginalCallback })
            calls.forEach { assertSame(calls[0].signal, it.signal); assertFalse(it.signal.isCanceled) }
            assertEquals(0, session.genericCalls.get())
            fixture.act { assertEquals(Color.GREEN, requireNotNull(it.sheetFrame).bitmap.getPixel(32, 32)) }
        } finally { release.countDown() }
    }

    @Test fun nativeRequiredZoomSkipsObsoleteScaleAndRetainsSameScaleCompletions() = fixture().use { fixture ->
        val session = NativeWorkbook()
        fixture.open(fixture.owned(session), fixture.file())
        val first = SheetViewport(3, 0.0, 0.0, 1.0, 512, 512)
        val obsolete = first.copy(scale = 2.0)
        val latest = first.copy(scale = 4.0)
        val pan = latest.copy(x = 128.0)
        fixture.act { reader ->
            reader.setAppearance(ThemeSettings(mode = ReadingMode.ADAPTIVE))
            ReaderModel::class.java.getDeclaredField("previewSaved").apply { isAccessible = true; setBoolean(reader, true) }
            reader.requestSheetViewport(first)
        }
        fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, first) && !it.sheetWorkerRunning() }
        lateinit var ready: SheetFrame
        fixture.act { ready = requireNotNull(it.sheetFrame) }
        val obsoleteEntered = CountDownLatch(1)
        val obsoleteRelease = CountDownLatch(1)
        val latestEntered = CountDownLatch(1)
        val latestRelease = CountDownLatch(1)
        session.before = { request, signal ->
            when (request) {
                obsolete -> { obsoleteEntered.countDown(); awaitRelease(obsoleteRelease, signal) }
                latest -> { latestEntered.countDown(); awaitRelease(latestRelease, signal) }
                else -> Unit
            }
        }
        try {
            fixture.act { it.requestSheetViewport(obsolete) }
            assertTrue(obsoleteEntered.await(5, TimeUnit.SECONDS))
            fixture.act { it.requestSheetViewport(latest) }
            obsoleteRelease.countDown()
            assertTrue(latestEntered.await(5, TimeUnit.SECONDS))
            assertTrue(session.calls[1].original.isRecycled)
            assertEquals(1, session.themed.get())
            fixture.act { reader ->
                assertSame(ready, reader.sheetFrame)
                assertEquals(Color.GREEN, ready.bitmap.getPixel(32, 32))
                reader.requestSheetViewport(pan)
                assertSame(ready, reader.sheetFrame)
            }
            latestRelease.countDown()
            fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, pan) && !it.sheetWorkerRunning() }
            val calls = session.calls.toList()
            assertEquals(listOf(first, obsolete, latest, pan), calls.map { it.viewport })
            for (call in calls.drop(1)) {
                assertSame(calls[1].signal, call.signal)
                assertFalse(call.signal.isCanceled)
            }
            fixture.act { reader ->
                reader.requestSheetViewport(latest)
                assertFalse(reader.sheetsLoading)
                assertTrue(covers(reader.sheetFrame, latest))
                assertSame(calls[2].original, reader.sheetFrame?.bitmap)
                assertEquals(Color.GREEN, calls[2].original.getPixel(32, 32))
                assertFalse(ready.bitmap.isRecycled)
            }
            assertEquals(calls, session.calls.toList())
        } finally {
            obsoleteRelease.countDown()
            latestRelease.countDown()
        }
    }

    @Test fun wrappedWorksheetWithoutNativeSupportUsesGenericWorker() = fixture().use { fixture ->
        val session = NativeWorkbook(available = false)
        fixture.open(fixture.owned(session), fixture.file())
        val request = SheetViewport(3, 0.0, 0.0, 1.0, 512, 512)
        fixture.act { reader ->
            reader.setAppearance(ThemeSettings(mode = ReadingMode.ADAPTIVE))
            ReaderModel::class.java.getDeclaredField("previewSaved").apply { isAccessible = true; setBoolean(reader, true) }
            reader.requestSheetViewport(request)
        }
        fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, request) && !it.sheetWorkerRunning() }
        assertTrue(session.calls.isEmpty())
        assertEquals(1, session.genericCalls.get())
        assertEquals(listOf(request), session.delegate.requests.toList())
        fixture.act { assertEquals(Color.MAGENTA, requireNotNull(it.sheetFrame).bitmap.getPixel(32, 32)) }
    }

    @Test fun requiredVisiblePatchSuppliesAllMissingTilesBeforeDirectionalFringe() = fixture().use { fixture ->
        val session = FakeWorkbook()
        fixture.open(session, fixture.file())
        val cached = SheetViewport(3, 2048.0, 2048.0, 1.0, 512, 512)
        val ordinary = SheetViewport(3, 2112.0, 2112.0, 1.0, 1464, 2304)
        val visible = SheetViewport(3, 2304.0, 2304.0, 1.0, 1080, 1400)
        val required = SheetViewport(3, 2048.0, 2048.0, 1.0, 1536, 2048)
        val bytes = WORKSHEET_TILE_BYTES
        fixture.act { reader ->
            ReaderModel::class.java.getDeclaredField("previewSaved").apply { isAccessible = true; setBoolean(reader, true) }
            ReaderModel::class.java.getDeclaredField("sheetRegionBudget\$delegate").apply {
                isAccessible = true
                set(reader, lazyOf(3L * ordinary.width * ordinary.height * 4L + 13L * bytes))
            }
            reader.requestSheetViewport(cached)
        }
        fixture.await { covers(it.sheetFrame, cached) && !it.sheetsLoading }
        lateinit var existing: Bitmap
        fixture.act { existing = requireNotNull(it.sheetFrame).bitmap }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        session.before = { request, signal ->
            if (request == required) { entered.countDown(); awaitRelease(release, signal) }
        }
        try {
            fixture.act { it.requestSheetViewport(ordinary, visible = visible, motionX = 1.0, motionY = 1.0) }
            assertTrue("Required visible patch entered the renderer", entered.await(5, TimeUnit.SECONDS))
            assertEquals("No optional work may enter before the missing visible tiles", listOf(cached, required), session.requests.toList())
            release.countDown()
            fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, visible) && !it.sheetsLoading }
            fixture.act { reader ->
                val regions = requireNotNull(reader.sheetFrame).regions
                assertEquals(12, regions.size)
                assertSame("The already cached tile retains its pixel identity", existing,
                    regions.single { it.viewport == cached }.bitmap)
                assertFalse(existing.isRecycled)
            }
            assertEquals("One required native request supplies every missing visible tile",
                listOf(cached, required), session.requests.take(2))
            assertEquals(1, session.maximumActive.get())
        } finally { release.countDown() }
    }


    @Test fun adjacentRegionsCoverIntermediateRequestsWithoutMovingTheirPixelOrigins() = fixture().use { fixture ->
        val session = FakeWorkbook().apply { color = { if (it.x == 0.0) Color.MAGENTA else Color.CYAN } }
        fixture.open(session, fixture.file())
        fixture.act { reader -> ReaderModel::class.java.getDeclaredField("previewSaved").apply {
            isAccessible = true; setBoolean(reader, true)
        } }
        val first = SheetViewport(3, 0.0, 0.0, 1.0, 512, 512)
        val second = first.copy(x = 512.0)
        fixture.act { it.requestSheetViewport(first) }
        fixture.await { it.sheetFrame?.viewport == first && !it.sheetsLoading }
        fixture.act { it.requestSheetViewport(second) }
        fixture.await { it.sheetFrame?.viewport == second && !it.sheetsLoading }
        fixture.act { reader ->
            val union = first.copy(x = 256.0)
            reader.requestSheetViewport(union)
            val frame = requireNotNull(reader.sheetFrame)
            assertTrue(worksheetRegionsCover(union, frame.regions.size) { frame.regions[it].viewport })
            assertTrue("Pixels retain their actual raster origin", frame.viewport == first || frame.viewport == second)
            val regionBorrow = ReaderModel::class.java.getDeclaredField("sheetRegions").apply { isAccessible = true }
            val revision = reader.sheetSelectionRevision
            repeat(4) { step ->
                val fractional = union.copy(x = union.x + step * .125)
                val pose = SheetPosition(3, x = fractional.x)
                reader.updateSheetPosition(pose)
                val returned = reader.requestSheetViewport(fractional)
                assertSame("Covered fractional pan returns the existing published frame", frame, returned)
                assertEquals("Raster reuse must not quantize the live pose", pose, reader.sheetPosition)
                assertSame("Equal-overlap sources must not alternate on repeated requests", frame.bitmap, reader.sheetFrame?.bitmap)
                assertSame("Covered refresh reuses the published region borrow", frame.regions, regionBorrow.get(reader))
                assertEquals(revision, reader.sheetSelectionRevision)
                assertTrue(covers(returned, fractional))
            }
            assertEquals(Color.MAGENTA, frame.regions.single { it.viewport == first }.bitmap.getPixel(32, 32))
            assertEquals(Color.CYAN, frame.regions.single { it.viewport == second }.bitmap.getPixel(32, 32))
            // A same-sized but different visible tile set must not reuse the old region list.
            for (request in listOf(second, first, union)) {
                val returned = requireNotNull(reader.requestSheetViewport(request))
                assertTrue(covers(returned, request))
                assertEquals(if (request == union) 2 else 1, returned.regions.size)
                assertSame("The current cache borrow follows the actual visible tiles", returned.regions, regionBorrow.get(reader))
                if (request != union) assertEquals(if (request == first) Color.MAGENTA else Color.CYAN,
                    returned.bitmap.getPixel(32, 32))
            }
            assertFalse(reader.sheetsLoading)
        }
        assertEquals("A rectangle spanning cached tiles needs no native reraster", listOf(first, second), session.requests.toList())
        assertTrue(session.images.none { it.isRecycled })
        fixture.await { !it.sheetWorkerRunning() }

        val startup = second.copy(width = 1024)
        val redirected = first.copy(width = 2048)
        val required = second.copy(width = 1536)
        val keys = (0L..3L).map { WorksheetTileKey(first.sheet, first.scale, it, 0) }
        val frameAppearance = ReaderModel::class.java.getDeclaredField("sheetFrameAppearance").apply { isAccessible = true }
        lateinit var borrowed: SheetFrame
        lateinit var appearance: ThemeSettings
        var owner = 0L
        var revision = 0L
        fixture.act { reader ->
            borrowed = requireNotNull(reader.sheetFrame)
            owner = reader.documentId
            revision = reader.sheetSelectionRevision
            appearance = reader.effectiveSettings
            ReaderModel::class.java.getDeclaredField("sheetRegionBudget\$delegate").apply {
                isAccessible = true
                set(reader, lazyOf(3L * redirected.width * redirected.height * 4L + 4L * WORKSHEET_TILE_BYTES))
            }
            reader.requestWithSheetStartupCallback(startup) {
                val removed = requireNotNull(reader.sheetCache().remove(keys[1]))
                assertSame(borrowed.regions.single { it.viewport == second }.bitmap, removed.bitmap)
                reader.requestSheetViewport(redirected)
            }
        }
        fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, redirected) && !it.sheetWorkerRunning() }
        assertEquals("The first patch after the callback must cover exactly the fresh misses",
            listOf(first, second, required), session.requests.toList())
        fixture.act { reader ->
            val ready = requireNotNull(reader.sheetFrame)
            assertEquals(owner, reader.documentId)
            assertEquals(revision, reader.sheetSelectionRevision)
            assertEquals(appearance, frameAppearance.get(reader))
            assertEquals("The four visible tiles fit the cache in access order", keys, reader.sheetCache().keys.toList())
            assertSame(borrowed.regions.single { it.viewport == first }.bitmap, ready.regions.first().bitmap)
            assertNotSame(borrowed.regions.single { it.viewport == second }.bitmap, ready.regions[1].bitmap)
            assertTrue(borrowed.regions.none { it.bitmap.isRecycled })
            assertTrue(ready.regions.none { it.bitmap.isRecycled })
        }
        assertEquals(1, session.maximumActive.get())
    }

    @Test fun overlappingCoastRetainsStartingPixelsForImmediateReverseWithinTheByteBudget() = fixture().use { fixture ->
        val session = FakeWorkbook()
        fixture.open(session, fixture.file())
        val first = SheetViewport(3, 0.0, 0.0, 1.0, 512, 512)
        val bytes = first.width.toLong() * first.height * 4L
        fixture.act { reader ->
            ReaderModel::class.java.getDeclaredField("previewSaved").apply { isAccessible = true; setBoolean(reader, true) }
            // Nine retained tiles plus the three-buffer reservation for a visible tile.
            ReaderModel::class.java.getDeclaredField("sheetRegionBudget\$delegate").apply {
                isAccessible = true; set(reader, lazyOf(12L * bytes))
            }
            reader.requestSheetViewport(first)
        }
        fixture.await { it.sheetFrame?.viewport == first && !it.sheetsLoading }
        lateinit var startingPixels: Bitmap
        fixture.act { startingPixels = requireNotNull(it.sheetFrame).bitmap }
        val traversal = (1..8).map { first.copy(x = it * 512.0) }
        for (request in traversal) {
            fixture.act { it.requestSheetViewport(request) }
            fixture.await { it.sheetFrame?.viewport == request && !it.sheetsLoading }
        }
        fixture.act { reader ->
            reader.requestSheetViewport(first)
            val frame = requireNotNull(reader.sheetFrame)
            assertSame("Reversing must immediately reuse the original full-quality pixels", startingPixels, frame.bitmap)
            assertEquals(first, frame.viewport)
            assertFalse(reader.sheetsLoading)
            assertTrue(frame.regions.sumOf { it.bitmap.allocationByteCount.toLong() } <= 9L * bytes)
        }
        assertEquals("Coast history must not force a native rerender on return", listOf(first) + traversal, session.requests.toList())

        // The return touched the first tile. The tenth tile must evict the oldest untouched tile.
        val beyond = first.copy(x = 9 * 512.0)
        fixture.act { it.requestSheetViewport(beyond) }
        fixture.await { it.sheetFrame?.viewport == beyond && !it.sheetsLoading }
        fixture.act { reader ->
            val frame = requireNotNull(reader.requestSheetViewport(first))
            assertSame("Cache pressure must keep the just-revisited tile", startingPixels, frame.bitmap)
            assertEquals(first, frame.viewport)
            assertFalse(reader.sheetsLoading)
        }
        assertEquals(listOf(first) + traversal + beyond, session.requests.toList())

        val evicted = traversal.first()
        fixture.act { it.requestSheetViewport(evicted) }
        fixture.await { it.sheetFrame?.viewport == evicted && !it.sheetsLoading }
        assertEquals("Only the least-recently used tile needs another raster",
            listOf(first) + traversal + beyond + evicted, session.requests.toList())
        assertTrue(session.images.none { it.isRecycled })
        assertEquals(1, session.maximumActive.get())
    }

    @Test fun coveredPinchKeepsLatestDemandAcrossDrainedWorkAndRefinesOnEndAlone() = assertCoveredPinchWake()

    @Test fun pinchEndDuringBlockedReplyStillRefinesLatestDemand() = assertCoveredPinchWake(endDuringIo = true)

    @Test fun pinchEndFromFinishingWorkerPublicationCannotLoseFinalWake() =
        assertCoveredPinchWake(endDuringFinalPublication = true)

    private fun assertCoveredPinchWake(endDuringIo: Boolean = false,
        endDuringFinalPublication: Boolean = false) = fixture().use { fixture ->
        val session = NativeWorkbook()
        fixture.open(fixture.owned(session), fixture.file())
        val first = SheetViewport(3, 0.0, 0.0, 1.0, 512, 512)
        val busy = first.copy(scale = 2.0)
        val latest = first.copy(scale = 3.0)
        fixture.act { it.setAppearance(ThemeSettings(ReadingMode.ADAPTIVE)); it.requestSheetViewport(first) }
        fixture.await { covers(it.sheetFrame, first) && !it.sheetWorkerRunning() }
        lateinit var retained: SheetFrame
        fixture.act { retained = requireNotNull(it.sheetFrame) }
        val pauses = session.delegate.pauses.get()
        var observer: Job? = null
        val observedEndingWorker = AtomicBoolean()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        session.before = { request, signal -> if (request == busy) { entered.countDown(); awaitRelease(release, signal) } }
        try {
            fixture.act { it.requestSheetViewport(busy) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            fixture.act { reader ->
                reader.setSheetZooming(true)
                reader.requestSheetViewport(first.copy(scale = 2.5))
                reader.requestSheetViewport(latest)
                assertSame(retained, reader.sheetFrame)
                assertFalse("Retained coverage is not crisp completion", covers(reader.sheetFrame, latest))
                if (endDuringIo) reader.setSheetZooming(false)
                if (endDuringFinalPublication) {
                    observer = reader.viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                        reader.changes.collect {
                            if (!reader.sheetsLoading && reader.sheetWorkerRunning() &&
                                observedEndingWorker.compareAndSet(false, true)) {
                                assertEquals(Looper.getMainLooper(), Looper.myLooper())
                                reader.setSheetZooming(false)
                            }
                        }
                    }
                }
            }
            release.countDown()
            if (!endDuringIo && !endDuringFinalPublication) {
                fixture.await { assertNull(it.sheetsError); !it.sheetWorkerRunning() }
                assertEquals("The drained loop must not start intermediate covered zooms", listOf(first, busy),
                    session.calls.map { it.viewport })
                fixture.act { reader ->
                    assertSame(retained, reader.sheetFrame)
                    reader.setSheetZooming(false) // No repeated request or changed pose to rescue the wake.
                }
            }
            assertEquals(Color.GREEN, retained.bitmap.getPixel(32, 32))
            assertFalse(retained.bitmap.isRecycled)
            fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, latest) && !it.sheetWorkerRunning() }
            assertEquals(listOf(first, busy, latest), session.calls.map { it.viewport })
            assertTrue("Latest scale must retire the in-flight old scale", session.calls[1].original.isRecycled)
            if (endDuringFinalPublication) assertTrue("Must exercise end while the finishing Task is active", observedEndingWorker.get())
            fixture.act { reader ->
                requireNotNull(reader.sheetFrame).regions.forEach { assertEquals(Color.GREEN, it.bitmap.getPixel(32, 32)) }
                reader.setSheetZooming(false)
            }
            assertEquals("Repeated end is idempotent", 3, session.calls.size)
            assertEquals("Coalescing must not pause/restart the workbook", pauses, session.delegate.pauses.get())
            assertEquals(0, session.genericCalls.get())
        } finally { release.countDown(); observer?.cancel() }
    }

    @Test fun uncoveredPanStartsWhileZoomStillOwnsInput() = fixture().use { fixture ->
        val session = NativeWorkbook()
        fixture.open(fixture.owned(session), fixture.file())
        val first = SheetViewport(3, 0.0, 0.0, 1.0, 512, 512)
        val covered = first.copy(scale = 2.0)
        val exposed = covered.copy(x = 512.0)
        fixture.act { it.setAppearance(ThemeSettings(ReadingMode.ADAPTIVE)); it.requestSheetViewport(first) }
        fixture.await { covers(it.sheetFrame, first) && !it.sheetWorkerRunning() }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        session.before = { request, signal -> if (request == exposed) { entered.countDown(); awaitRelease(release, signal) } }
        try {
            fixture.act { reader ->
                reader.setSheetZooming(true)
                reader.requestSheetViewport(covered)
                assertFalse(reader.sheetWorkerRunning())
                reader.requestSheetViewport(exposed)
            }
            assertTrue("Uncovered visible pixels must start before zoom ends", entered.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(first, exposed), session.calls.map { it.viewport })
            release.countDown()
            fixture.await { covers(it.sheetFrame, exposed) && !it.sheetWorkerRunning() }
            fixture.act { it.setSheetZooming(false) }
            assertEquals(listOf(first, exposed), session.calls.map { it.viewport })
        } finally { release.countDown() }
    }

    @Test fun zoomRetirementDoesNotScheduleInactiveHostAndPauseClearsDeferral() = fixture().use { fixture ->
        val session = NativeWorkbook()
        fixture.open(fixture.owned(session), fixture.file())
        val first = SheetViewport(3, 0.0, 0.0, 1.0, 512, 512)
        val latest = first.copy(scale = 2.0)
        fixture.act { it.setAppearance(ThemeSettings(ReadingMode.ADAPTIVE)); it.requestSheetViewport(first) }
        fixture.await { covers(it.sheetFrame, first) && !it.sheetWorkerRunning() }
        fixture.act { reader ->
            reader.setSheetZooming(true)
            reader.requestSheetViewport(latest)
            reader.setSheetZooming(false, resume = false)
            assertFalse("Inactive-host retirement must not start a worker", reader.sheetWorkerRunning())
            reader.setSheetZooming(true)
            reader.setAppVisible(false)
            reader.setAppVisible(true)
        }
        fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, latest) && !it.sheetWorkerRunning() }
        assertEquals(listOf(first, latest), session.calls.map { it.viewport })
        fixture.act { reader ->
            val revision = reader.sheetSelectionRevision
            reader.selectSheet(1)
            reader.setSheetZooming(true, revision = revision) // Retired callback cannot hold the new owner.
        }
        fixture.await { it.sheetGeometry?.sheet?.index == 1 && !it.sheetWorkerRunning() }
        val nextSheet = latest.copy(sheet = 1)
        fixture.act { it.requestSheetViewport(nextSheet) }
        fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, nextSheet) && !it.sheetWorkerRunning() }
    }

    @Test fun directionChangesReuseRegionsWithoutSpeculativeNativeRequests() = fixture().use { fixture ->
        val session = FakeWorkbook()
        fixture.open(session, fixture.file())
        fixture.act { reader -> ReaderModel::class.java.getDeclaredField("previewSaved").apply {
            isAccessible = true; setBoolean(reader, true)
        } }
        val first = SheetViewport(3, 0.0, 0.0, 1.0, 512, 512)
        val second = first.copy(x = 512.0)
        fixture.act { it.requestSheetViewport(first) }
        fixture.await { it.sheetFrame?.viewport == first && !it.sheetsLoading }
        lateinit var original: Bitmap
        fixture.act { original = requireNotNull(it.sheetFrame).bitmap; it.requestSheetViewport(second) }
        fixture.await { it.sheetFrame?.viewport == second && !it.sheetsLoading }
        fixture.act { reader ->
            val returned = reader.requestSheetViewport(first)
            assertSame("Cached pan returns its drawable frame synchronously", reader.sheetFrame, returned)
            assertSame(original, reader.sheetFrame?.bitmap)
            assertEquals(first, reader.sheetFrame?.viewport)
            assertFalse(reader.sheetsLoading)
            reader.requestSheetViewport(second)
            assertEquals(second, reader.sheetFrame?.viewport)
            assertFalse(reader.sheetsLoading)
        }
        assertEquals("Only the two requested regions enter the renderer", listOf(first, second), session.requests.toList())
        assertFalse(original.isRecycled)
        assertEquals(1, session.maximumActive.get())
    }

    @Test fun visibleDemandRunsImmediatelyAfterAnInFlightDirectionalFringe() = fixture().use { fixture ->
        val session = FakeWorkbook()
        fixture.open(session, fixture.file())
        val first = SheetViewport(3, 512.0, 0.0, 1.0, 512, 512)
        val fringe = first.copy(x = 1024.0)
        val jump = first.copy(x = 2048.0)
        val bytes = first.width.toLong() * first.height * 4L
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        session.before = { request, signal ->
            if (request == fringe) { entered.countDown(); awaitRelease(release, signal) }
        }
        try {
            fixture.act { reader ->
                ReaderModel::class.java.getDeclaredField("previewSaved").apply {
                    isAccessible = true; setBoolean(reader, true)
                }
                ReaderModel::class.java.getDeclaredField("sheetRegionBudget\$delegate").apply {
                    isAccessible = true; set(reader, lazyOf(5L * bytes))
                }
                reader.requestSheetViewport(first, motionX = 1.0)
            }
            assertTrue("Finite motion spends one spare tile on forward fringe", entered.await(5, TimeUnit.SECONDS))
            fixture.act { it.requestSheetViewport(jump) }
            release.countDown()
            fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, jump) && !it.sheetsLoading }
            assertEquals("Visible demand preempts the next fringe after native completion",
                listOf(first, fringe, jump), session.requests.toList())
            assertEquals(1, session.maximumActive.get())
        } finally { release.countDown() }
    }

    @Test fun failureAndRetryCannotTreatDiscardedUnionRegionsAsRendered() = fixture().use { fixture ->
        val session = FakeWorkbook()
        fixture.open(session, fixture.file())
        fixture.act { reader -> ReaderModel::class.java.getDeclaredField("previewSaved").apply {
            isAccessible = true; setBoolean(reader, true)
        } }
        val right = SheetViewport(3, 512.0, 0.0, 1.0, 512, 512)
        val left = right.copy(x = 0.0)
        val union = right.copy(x = 256.0)
        val failed = right.copy(x = 1536.0)
        fixture.act { it.requestSheetViewport(right) }
        fixture.await { it.sheetFrame?.viewport == right && !it.sheetsLoading }
        fixture.act { it.requestSheetViewport(left) }
        fixture.await { it.sheetFrame?.viewport == left && !it.sheetsLoading }
        fixture.act { it.requestSheetViewport(union) }
        assertEquals(listOf(right, left), session.requests.toList())
        val failures = AtomicInteger()
        session.before = { request, _ -> if (request == failed && failures.getAndIncrement() == 0)
            throw IOException("Visible region failed") }
        fixture.act { it.requestSheetViewport(failed) }
        fixture.await { it.sheetsError == "Visible region failed" && !it.sheetsLoading }
        fixture.act { it.retrySheet() }
        fixture.await { assertNull(it.sheetsError); it.sheetFrame?.viewport == failed && !it.sheetsLoading }
        fixture.act { it.requestSheetViewport(union) }
        fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, union) && !it.sheetsLoading }
        assertEquals(listOf(right, left, failed, failed, left, right), session.requests.toList())
        fixture.act { reader ->
            val frame = requireNotNull(reader.sheetFrame)
            assertTrue(worksheetRegionsCover(union, frame.regions.size) { frame.regions[it].viewport })
        }
        assertTrue("Previously published pixels remain drawable", session.images.none { it.isRecycled })
        fixture.act { assertTrue(requireNotNull(it.sheetFrame).regions.none { region -> region.bitmap.isRecycled }) }
        assertEquals(1, session.maximumActive.get())
    }

    @Test fun noSpareRetentionBudgetKeepsPrimaryAndStillRendersVisibleRequests() = fixture().use { fixture ->
        val session = FakeWorkbook()
        fixture.open(session, fixture.file())
        fixture.act { reader -> ReaderModel::class.java.getDeclaredField("previewSaved").apply {
            isAccessible = true; setBoolean(reader, true)
        } }
        // Control only the optional cache envelope; do not allocate giant bitmaps to induce OOM.
        val budget = ReaderModel::class.java.getDeclaredField("sheetRegionBudget\$delegate").apply { isAccessible = true }
        val first = SheetViewport(3, 0.0, 0.0, 1.0, 512, 512)
        val second = first.copy(x = 512.0)
        fixture.act { budget.set(it, lazyOf(0L)); it.requestSheetViewport(first) }
        fixture.await { it.sheetFrame?.viewport == first && !it.sheetsLoading }
        fixture.act { it.requestSheetViewport(second) }
        fixture.await { it.sheetFrame?.viewport == second && !it.sheetsLoading }
        fixture.act {
            assertEquals(1, requireNotNull(it.sheetFrame).regions.size)
            // Three patch buffers and one visible tile leave only half a tile for directional fringe.
            budget.set(it, lazyOf(4L * WORKSHEET_TILE_BYTES + WORKSHEET_TILE_BYTES / 2))
            it.requestSheetViewport(first, motionX = -1.0)
        }
        fixture.await { it.sheetFrame?.viewport == first && !it.sheetsLoading && !it.sheetWorkerRunning() }
        assertEquals(listOf(first, second, first), session.requests.toList())
        assertTrue("Eviction must not recycle already-published pixels", session.images.none { it.isRecycled })
        assertEquals(1, session.maximumActive.get())
    }

    @Test fun busyRenderKeepsOnlyTheNewestViewportAndRetainsPublishedPixels() = fixture().use { fixture ->
        val session = FakeWorkbook()
        fixture.open(session, fixture.file())
        val first = SheetViewport(3, 0.0, 0.0, 1.0, 512, 512)
        val latest = first.copy(x = 1536.0)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        session.before = { request, signal ->
            if (request == first) { entered.countDown(); awaitRelease(release, signal) }
        }
        try {
            fixture.act { assertEquals(3, it.sheetPosition.sheet); it.requestSheetViewport(first) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            fixture.act { reader ->
                listOf(512.0, 1024.0, 1536.0).forEach { reader.requestSheetViewport(first.copy(x = it)) }
            }
            release.countDown()
            fixture.await { assertNull(it.sheetsError); it.sheetFrame?.viewport == latest && !it.sheetsLoading }
            assertEquals(listOf(first, latest), session.requests.toList())
            assertEquals(1, session.maximumActive.get())
            assertTrue("Published earlier frames must remain drawable during transitions", session.images.none { it.isRecycled })
            fixture.act { reader -> repeat(5) { reader.requestSheetViewport(latest) }; assertFalse(reader.sheetsLoading) }
            assertEquals(2, session.requests.size)
        } finally { release.countDown() }
    }

    @Test fun visibleRequestInterruptsOptionalCoverWaitWithoutRestartingTheWorker() = fixture().use { fixture ->
        val session = FakeWorkbook()
        fixture.open(session, fixture.file())
        val delayField = ReaderModel::class.java.getDeclaredField("sheetCoverDelay").apply { isAccessible = true }
        val wakeField = ReaderModel::class.java.getDeclaredField("sheetCoverWake").apply { isAccessible = true }
        val first = SheetViewport(3, 0.0, 0.0, 1.0, 512, 512)
        val next = first.copy(x = 1536.0, y = 1024.0)
        // Make waiting for the optional thumbnail unambiguously different from waking for
        // visible work. This is a scheduler oracle, not a device latency benchmark.
        fixture.act { delayField.setLong(it, 60_000L); it.requestSheetViewport(first) }
        fixture.await { it.sheetFrame?.viewport == first && wakeField.get(it) != null }
        val pauses = session.pauses.get()
        fixture.act { it.requestSheetViewport(next) }
        fixture.await { assertNull(it.sheetsError); it.sheetFrame?.viewport == next }
        assertEquals(listOf(first, next), session.requests.toList())
        assertEquals("Idle cover debounce does not tear down the resident workbook", pauses, session.pauses.get())
        assertEquals(1, session.maximumActive.get())
    }

    @Test fun failedViewportOnlyRetriesWhenTheViewportChanges() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.SHEET_VIEWPORT_RECOVERY)
        fixture().use { fixture ->
            val session = FakeWorkbook()
            fixture.open(session, fixture.file())
            val first = SheetViewport(3, 0.0, 0.0, 1.0, 512, 512)
            val failed = first.copy(scale = .25)
            val zoomed = first.copy(scale = 2.0)
            val reason = "Worksheet formatting exceeds the visible-cell limit; zoom in or reduce the print range"
            fixture.act { it.requestSheetViewport(first) }
            fixture.await { it.sheetFrame?.viewport == first && !it.sheetsLoading }
            lateinit var retained: Bitmap
            fixture.act { retained = requireNotNull(it.sheetFrame).bitmap }
            session.before = { request, _ -> if (request == failed) throw IOException(reason) }
            fixture.act { it.requestSheetViewport(failed) }
            fixture.await { it.sheetsError == reason && !it.sheetsLoading }
            fixture.act { reader ->
                repeat(5) { reader.requestSheetViewport(failed) }
                reader.requestSheetViewport(zoomed, reader.documentId + 1)
                assertEquals(reason, reader.sheetsError)
                assertFalse(reader.sheetsLoading)
                assertSame(retained, reader.sheetFrame?.bitmap)
            }
            assertEquals(listOf(first, failed), session.requests.toList())
            fixture.act { it.requestSheetViewport(zoomed) }
            fixture.await { assertNull(it.sheetsError); it.sheetFrame?.viewport == zoomed && !it.sheetsLoading }
            assertEquals(listOf(first, failed, zoomed), session.requests.toList())
            assertEquals(1, session.maximumActive.get())
            assertFalse("Retained pixels stay drawable while recovery renders", retained.isRecycled)
        }
    }

    @Test fun boundedRetainedZoomKeepsTheOldFrameUntilEveryNewTileIsReady() = fixture().use { fixture ->
        val session = FakeWorkbook()
        fixture.open(session, fixture.file())
        val pose = SheetPosition(3, x = 0.0, y = 0.0, zoom = 1f)
        val zoom = pose.copy(x = .5, y = .5, zoom = 2f)
        val first = worksheetRequest(pose, 1024.0, 896.0, 1.0)
        val target = worksheetRequest(zoom, 1024.0, 896.0, 1.0)
        val firstVisible = first.copy(width = 1024, height = 896)
        val targetVisible = firstVisible.copy(x = .5, y = .5, scale = 2.0)
        val cap = 24L * 1024 * 1024
        fixture.act { reader ->
            reader.setAppearance(ThemeSettings(mode = ReadingMode.ADAPTIVE))
            ReaderModel::class.java.getDeclaredField("previewSaved").apply { isAccessible = true; setBoolean(reader, true) }
            ReaderModel::class.java.getDeclaredField("sheetRegionBudget\$delegate").apply {
                isAccessible = true; set(reader, lazyOf(cap))
            }
            reader.requestSheetViewport(first, visible = firstVisible)
        }
        fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, firstVisible) && !it.sheetWorkerRunning() }
        lateinit var retained: SheetFrame
        lateinit var wanted: List<WorksheetTile>
        fixture.act { reader ->
            retained = requireNotNull(reader.sheetFrame)
            val sheet = requireNotNull(reader.sheetGeometry).sheet
            wanted = planWorksheetTiles(targetVisible, sheet.width, sheet.height).visible
            assertEquals(4, retained.regions.size)
            assertEquals(6, wanted.size)
        }
        val protectedBytes = (retained.regions.size + wanted.size) * WORKSHEET_TILE_BYTES
        assertTrue(protectedBytes > cap - worksheetRequiredPatchReserve(target))
        val secondBatch = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        session.color = { Color.CYAN }
        session.before = { request, signal ->
            if (request.scale == target.scale && calls.incrementAndGet() == 2) {
                secondBatch.countDown()
                awaitRelease(release, signal)
            }
        }
        try {
            fixture.act { it.requestSheetViewport(target, visible = targetVisible) }
            assertTrue("A second bounded batch must start", secondBatch.await(5, TimeUnit.SECONDS))
            fixture.act { reader ->
                assertSame(retained, reader.sheetFrame)
                assertTrue(reader.sheetsLoading)
                assertNull(reader.sheetsError)
                assertTrue(retained.regions.all { !it.bitmap.isRecycled })
                assertEquals(wanted.take(3).map { it.key }, reader.sheetCache().keys.filter { it.scale == target.scale })
                // Reverse whilst the second batch is in flight. Old cache keys still satisfy the pose.
                reader.requestSheetViewport(first, visible = firstVisible)
                assertSame(retained, reader.sheetFrame)
            }
            release.countDown()
            fixture.await { assertNull(it.sheetsError); it.sheetFrame === retained && !it.sheetWorkerRunning() }
            fixture.act { reader ->
                assertEquals(wanted.take(3).map { it.key }, reader.sheetCache().keys.filter { it.scale == target.scale })
                reader.requestSheetViewport(target, visible = targetVisible)
                assertSame(retained, reader.sheetFrame)
            }
            fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, targetVisible) && !it.sheetWorkerRunning() }
            fixture.act { reader ->
                val ready = requireNotNull(reader.sheetFrame)
                assertEquals(wanted.map { it.viewport }, ready.regions.map { it.viewport })
                assertTrue(ready.regions.all { it.bitmap.getPixel(16, 16) == Color.CYAN })
                assertTrue(retained.regions.all { !it.bitmap.isRecycled })
                val cache = reader.sheetCache()
                assertEquals(wanted.map { it.key }, cache.keys.filter { it.scale == target.scale })
                assertTrue(cache.size * WORKSHEET_TILE_BYTES <= cap - worksheetRequiredPatchReserve(target))
            }
        } finally { release.countDown() }
        val targetCalls = session.requests.filter { it.scale == target.scale }
        assertEquals(3, targetCalls.size)
        assertEquals(listOf(0.0, 256.0, 256.0), targetCalls.map { it.y })
        assertTrue(targetCalls.all { it.width == 1536 && it.height == 512 &&
            protectedBytes + worksheetRequiredPatchReserve(it) <= cap })
        assertEquals(1, session.maximumActive.get())
    }

    @Test fun changedVisibleDemandRecoversZoomBudgetWithinSamePaddedRequest() = fixture().use { fixture ->
        val session = FakeWorkbook()
        fixture.open(session, fixture.file())
        val initialPose = SheetPosition(3, x = 0.0, y = 0.0, zoom = 1f)
        val failedPose = initialPose.copy(x = .5, y = .5, zoom = 2f)
        val recoveredPose = failedPose.copy(x = 0.0, y = 0.0)
        val initial = worksheetRequest(initialPose, 2048.0, 1024.0, 1.0)
        val failed = worksheetRequest(failedPose, 2048.0, 1024.0, 1.0)
        val recovered = worksheetRequest(recoveredPose, 2048.0, 1024.0, 1.0)
        val initialVisible = SheetViewport(3, 0.0, 0.0, 1.0, 2048, 1024)
        val failedVisible = initialVisible.copy(x = .5, y = .5, scale = 2.0)
        val recoveredVisible = failedVisible.copy(x = 0.0, y = 0.0)
        assertEquals(SheetViewport(3, 0.0, 0.0, 2.0, 2240, 1216), failed)
        assertEquals(failed, recovered)
        fixture.act { reader ->
            reader.setAppearance(ThemeSettings(mode = ReadingMode.ADAPTIVE))
            ReaderModel::class.java.getDeclaredField("previewSaved").apply { isAccessible = true; setBoolean(reader, true) }
            // Pin the production low-RAM cap without inducing an allocation failure.
            ReaderModel::class.java.getDeclaredField("sheetRegionBudget\$delegate").apply {
                isAccessible = true; set(reader, lazyOf(24L * 1024 * 1024))
            }
            reader.requestSheetViewport(initial, visible = initialVisible)
        }
        fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, initialVisible) && !it.sheetWorkerRunning() }
        lateinit var retained: SheetFrame
        fixture.act { reader ->
            retained = requireNotNull(reader.sheetFrame)
            assertEquals(8, retained.regions.size)
            retained.regions.forEach { assertEquals(Color.MAGENTA, it.bitmap.getPixel(32, 32)) }
        }
        val initialCalls = session.requests.toList()
        assertTrue(initialCalls.isNotEmpty())
        session.color = { Color.CYAN }
        val reason = "Worksheet transition exceeds the pixel memory budget"
        // At pixel (1,1), 15 new + 8 retained slots leave 1 MiB. A full tile needs three 1 MiB buffers.
        fixture.act { it.requestSheetViewport(failed, visible = failedVisible) }
        fixture.await { it.sheetsError == reason && !it.sheetsLoading && !it.sheetWorkerRunning() }
        assertEquals("Admission fails before a raster call", initialCalls, session.requests.toList())
        fixture.act { reader ->
            repeat(3) { reader.requestSheetViewport(failed, visible = failedVisible) }
            assertNull(reader.requestSheetViewport(recovered, identity = reader.documentId + 1, visible = recoveredVisible))
            assertNull(reader.requestSheetViewport(recovered, revision = reader.sheetSelectionRevision + 1, visible = recoveredVisible))
            assertNull(reader.requestSheetViewport(recovered.copy(sheet = 1), visible = recoveredVisible.copy(sheet = 1)))
            assertEquals(reason, reader.sheetsError)
            assertFalse(reader.sheetsLoading)
            assertFalse(reader.sheetWorkerRunning())
            assertSame(retained, reader.sheetFrame)
            retained.regions.forEach { assertFalse(it.bitmap.isRecycled) }
        }
        assertEquals(initialCalls, session.requests.toList())
        // At origin, eight new + eight retained tiles and a bounded patch fit the same padded request.
        fixture.act { it.requestSheetViewport(recovered, visible = recoveredVisible) }
        fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, recoveredVisible) && !it.sheetWorkerRunning() }
        val completedCalls = session.requests.toList()
        val recoveryCalls = completedCalls.drop(initialCalls.size)
        assertTrue("Changed visible demand must render fresh current-scale pixels", recoveryCalls.isNotEmpty())
        assertTrue(recoveryCalls.all { it.sheet == 3 && it.scale == 2.0 })
        fixture.act { reader ->
            val ready = requireNotNull(reader.sheetFrame)
            assertEquals(8, ready.regions.size)
            ready.regions.forEach {
                assertEquals(2.0, it.viewport.scale, 0.0)
                assertFalse(it.bitmap.isRecycled)
                assertEquals(Color.CYAN, it.bitmap.getPixel(32, 32))
            }
            repeat(3) { reader.requestSheetViewport(recovered, visible = recoveredVisible) }
            assertNull(reader.sheetsError)
            assertFalse(reader.sheetsLoading)
            assertFalse(reader.sheetWorkerRunning())
            assertSame(ready, reader.sheetFrame)
            retained.regions.forEach {
                assertFalse("Published old pixels remain borrowed", it.bitmap.isRecycled)
                assertEquals(Color.MAGENTA, it.bitmap.getPixel(32, 32))
            }
        }
        assertEquals(completedCalls, session.requests.toList())
        assertEquals(1, session.maximumActive.get())
    }

    @Test fun hidingFrozenPanesRecoversZoomBudgetWithoutAnotherViewportRequest() = fixture().use { fixture ->
        val delegate = FakeWorkbook()
        val session = object : DocumentSession by delegate {
            override fun workbook(signal: CancellationSignal): WorkbookInfo = delegate.workbook(signal).let { book ->
                book.copy(sheets = book.sheets.map { it.copy(freezeRows = 1, freezeColumns = 1) })
            }
            override fun sheetGeometry(index: Int, signal: CancellationSignal): SheetGeometry {
                val geometry = delegate.sheetGeometry(index, signal)
                return SheetGeometry(geometry.sheet.copy(freezeRows = 1, freezeColumns = 1),
                    rowHeight = geometry.rowHeight, columnWidth = geometry.columnWidth)
            }
        }
        fixture.open(session, fixture.file())
        val initialPose = SheetPosition(3, x = 0.0, y = 0.0, zoom = 1f)
        val zoomPose = initialPose.copy(x = 512.0, y = 512.0, zoom = 2f)
        val initial = worksheetRequest(initialPose, 2048.0, 1024.0, 1.0)
        val zoomed = worksheetRequest(zoomPose, 2048.0, 1024.0, 1.0)
        val initialVisible = SheetViewport(3, 0.0, 0.0, 1.0, 2048, 1024)
        val zoomVisible = initialVisible.copy(x = 512.0, y = 512.0, scale = 2.0)
        assertEquals(SheetViewport(3, 480.0, 480.0, 2.0, 2240, 1216), zoomed)
        fixture.act { reader ->
            val geometry = requireNotNull(reader.sheetGeometry)
            fun tiles(request: SheetViewport, frozen: Boolean) = worksheetPaneRequests(geometry, request, frozen)
                .flatMap { planWorksheetTiles(it, geometry.sheet.width, geometry.sheet.height).visible }
                .distinctBy { it.key }
            val oldTiles = tiles(initialVisible, true)
            val frozenTiles = tiles(zoomVisible, true)
            val hiddenTiles = tiles(zoomVisible, false)
            assertEquals(8, oldTiles.size)
            assertEquals(15, frozenTiles.size)
            assertEquals(8, hiddenTiles.size)
            assertEquals(setOf(0L, 2L, 3L, 4L, 5L).flatMap { x -> setOf(0L, 2L, 3L).map { y -> x to y } }.toSet(),
                frozenTiles.map { it.key.gridX to it.key.gridY }.toSet())
            assertEquals(setOf(2L, 3L, 4L, 5L).flatMap { x -> setOf(2L, 3L).map { y -> x to y } }.toSet(),
                hiddenTiles.map { it.key.gridX to it.key.gridY }.toSet())
            val budget = 24L * 1024 * 1024
            val minimumReserve = worksheetRequiredPatchReserve(zoomed.copy(width = 512, height = 512))
            assertTrue((oldTiles.size + frozenTiles.size) * WORKSHEET_TILE_BYTES + minimumReserve > budget)
            assertTrue((oldTiles.size + hiddenTiles.size) * WORKSHEET_TILE_BYTES + minimumReserve <= budget)
            reader.setAppearance(ThemeSettings(mode = ReadingMode.ADAPTIVE))
            ReaderModel::class.java.getDeclaredField("previewSaved").apply { isAccessible = true; setBoolean(reader, true) }
            ReaderModel::class.java.getDeclaredField("sheetRegionBudget\$delegate").apply {
                isAccessible = true; set(reader, lazyOf(budget))
            }
            assertTrue(reader.showFrozenPanes)
            reader.requestSheetViewport(initial, visible = initialVisible)
        }
        fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, initialVisible) && !it.sheetWorkerRunning() }
        lateinit var retained: SheetFrame
        fixture.act { reader ->
            retained = requireNotNull(reader.sheetFrame)
            assertEquals(8, retained.regions.size)
            retained.regions.forEach { assertEquals(Color.MAGENTA, it.bitmap.getPixel(32, 32)) }
        }
        val initialCalls = delegate.requests.toList()
        assertTrue(initialCalls.isNotEmpty())
        delegate.color = { Color.CYAN }
        val reason = "Worksheet transition exceeds the pixel memory budget"
        fixture.act { reader ->
            reader.updateSheetPosition(zoomPose)
            reader.requestSheetViewport(zoomed, visible = zoomVisible)
        }
        fixture.await { it.sheetsError == reason && !it.sheetsLoading && !it.sheetWorkerRunning() }
        assertEquals("Fifteen new + eight retained slots fail before rasterization", initialCalls, delegate.requests.toList())
        fixture.act { reader ->
            repeat(3) { reader.requestSheetViewport(zoomed, visible = zoomVisible) }
            reader.toggleFrozenPanes(reader.documentId + 1)
            assertTrue("A stale owner cannot toggle panes or recover demand", reader.showFrozenPanes)
            assertEquals(reason, reader.sheetsError)
            assertSame(retained, reader.sheetFrame)
            assertFalse(reader.sheetWorkerRunning())
            assertEquals(initialCalls, delegate.requests.toList())
            reader.toggleFrozenPanes()
            assertFalse(reader.showFrozenPanes)
            // Baseline retains the error here. No later viewport request or Retry may rescue it.
            assertNull(reader.sheetsError)
        }
        fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, zoomVisible) && !it.sheetWorkerRunning() }
        val completedCalls = delegate.requests.toList()
        val recoveryCalls = completedCalls.drop(initialCalls.size)
        assertTrue("The toggle alone must start fresh current-scale work", recoveryCalls.isNotEmpty())
        assertTrue(recoveryCalls.all { it.sheet == 3 && it.scale == 2.0 })
        fixture.act { reader ->
            val ready = requireNotNull(reader.sheetFrame)
            assertEquals(8, ready.regions.size)
            ready.regions.forEach {
                assertEquals(2.0, it.viewport.scale, 0.0)
                assertFalse(it.bitmap.isRecycled)
                assertEquals(Color.CYAN, it.bitmap.getPixel(32, 32))
            }
            repeat(3) { reader.requestSheetViewport(zoomed, visible = zoomVisible) }
            assertNull(reader.sheetsError)
            assertFalse(reader.sheetsLoading)
            assertFalse(reader.sheetWorkerRunning())
            assertSame(ready, reader.sheetFrame)
            retained.regions.forEach {
                assertFalse("Published old pixels stay borrowed", it.bitmap.isRecycled)
                assertEquals(Color.MAGENTA, it.bitmap.getPixel(32, 32))
            }
        }
        assertEquals(completedCalls, delegate.requests.toList())
        assertEquals(1, delegate.maximumActive.get())
    }

    @Test fun returningToPublishedViewportDropsQueuedAndLateWork() {
        for (fail in listOf(false, true)) fixture().use { fixture ->
            val session = FakeWorkbook()
            fixture.open(session, fixture.file())
            val first = SheetViewport(3, 0.0, 0.0, 1.0, 512, 512)
            val busy = first.copy(x = 512.0)
            val queued = first.copy(x = 1024.0)
            fixture.act { it.requestSheetViewport(first) }
            fixture.await { it.sheetFrame?.viewport == first && !it.sheetsLoading }
            lateinit var retained: Bitmap
            fixture.act { retained = requireNotNull(it.sheetFrame).bitmap }
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            session.before = { request, signal ->
                if (request == busy) {
                    entered.countDown(); awaitRelease(release, signal)
                    if (fail) throw IOException("Viewport no longer requested")
                }
            }
            try {
                fixture.act { it.requestSheetViewport(busy) }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                fixture.act {
                    it.requestSheetViewport(queued)
                    it.requestSheetViewport(first)
                    assertSame(retained, it.sheetFrame?.bitmap)

                    // A small pan stays inside the same published tile while busy is blocked.
                    val frame = requireNotNull(it.sheetFrame)
                    val cache = it.sheetCache()
                    val reads = mutableListOf<WorksheetTileKey>()
                    val counted = object : java.util.LinkedHashMap<WorksheetTileKey, SheetRaster>(16, .75f, true) {
                        override fun get(key: WorksheetTileKey): SheetRaster? {
                            reads.add(key)
                            return super.get(key)
                        }
                    }
                    counted.putAll(cache)
                    val field = ReaderModel::class.java.getDeclaredField("sheetTiles").apply { isAccessible = true }
                    field.set(it, counted)
                    try {
                        val pan = first.copy(x = 1.0, width = first.width - 1)
                        assertSame(frame, it.requestSheetViewport(first, visible = pan))
                        val key = WorksheetTileKey(first.sheet, first.scale, 0L, 0L)
                        assertEquals(listOf(key), reads)
                        assertEquals(cache.keys.filter { previous -> previous != key } + key, counted.keys.toList())
                        assertFalse(it.sheetsLoading)
                    } finally {
                        field.set(it, cache)
                    }
                }
                release.countDown()
                fixture.await { assertNull(it.sheetsError); !it.sheetsLoading }
                fixture.act {
                    assertEquals(first, it.sheetFrame?.viewport)
                    assertSame("Returning to cached pixels must not rerender them", retained, it.sheetFrame?.bitmap)
                }
                assertEquals(listOf(first, busy), session.requests.toList())
                assertEquals(1, session.maximumActive.get())
                assertFalse(retained.isRecycled)
                assertTrue("The late tile may be cached for a future return", session.images.none { it.isRecycled })
            } finally { release.countDown() }
        }
    }

    @Test fun worksheetSessionSwapRetiresOnlyItsRasterMemoryDialog() {
        for (replaceDialog in listOf(false, true)) fixture().use { fixture ->
            fixture.await { it.documentFontsState.ready && it.documentFontsState.inventory != null }
            val initial = requireNotNull(fixture.reader.documentFontsState.inventory).generation
            val generation = if (initial == "b".repeat(64)) "c".repeat(64) else "b".repeat(64)
            val broken = NativeWorkbook().apply { before = { _, _ -> throw OutOfMemoryError("Raster target") } }
            val healthy = NativeWorkbook()
            val session = object : DocumentSession by broken, NativeSheetRasterSource by broken, DocumentFontRefreshableSession {
                override val documentFontGeneration = initial
                override fun prepareFontRefresh(fonts: DocumentFontSnapshot, signal: CancellationSignal): PreparedFontSession =
                    fonts.use { signal.throwIfCanceled(); PreparedFontSession(healthy, healthy.info, it.generation) }
            }
            fixture.open(session, fixture.file())
            val request = SheetViewport(3, 0.0, 0.0, 1.0, 512, 512)
            fixture.act { reader ->
                reader.setAppearance(ThemeSettings(mode = ReadingMode.ADAPTIVE))
                reader.requestSheetViewport(request)
            }
            fixture.await(allowError = true) { it.sheetsError == "Not enough memory." && it.error == it.sheetsError }
            var retained: ReaderModel.ErrorPresentation? = null
            fixture.act { reader ->
                if (replaceDialog) {
                    reader.showError("Not enough memory.")
                    retained = requireNotNull(reader.errorPresentation)
                }
                reader.refreshDocumentFonts(generation) {
                    val dir = File(fixture.context.root, "font-snapshot").apply { check(mkdir()) }
                    val manifest = File(dir, "manifest").apply { writeText(generation) }
                    DocumentFontSnapshot(generation, dir, manifest, emptyList()) { dir.deleteRecursively() }
                }
            }
            fixture.await(allowError = true) { reader ->
                reader.documentFontGeneration == generation && covers(reader.sheetFrame, request) && !reader.sheetsLoading
            }
            fixture.act { reader ->
                assertNull(reader.sheetsError)
                assertSame("Only the retired worksheet's dialog may disappear", retained, reader.errorPresentation)
            }
        }
    }

    @Test fun returnedSheetReplansAfterItsPreviousGeometryRequestFails() {
        for (oom in listOf(false, true)) fixture().use { fixture ->
            val delegate = FakeWorkbook()
            val attempts = AtomicInteger()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val session = object : DocumentSession by delegate {
                override fun sheetGeometry(index: Int, signal: CancellationSignal): SheetGeometry {
                    if (index == 1 && attempts.incrementAndGet() == 1) {
                        entered.countDown()
                        awaitRelease(release, signal)
                        if (oom) throw OutOfMemoryError("Retired selection")
                        throw IOException("Retired selection")
                    }
                    return delegate.sheetGeometry(index, signal)
                }
            }
            fixture.open(session, fixture.file())
            val request = SheetViewport(1, 0.0, 0.0, 1.0, 512, 512)
            try {
                fixture.act { it.selectSheet(1) }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                fixture.act { reader ->
                    reader.selectSheet(3)
                    reader.selectSheet(1)
                    reader.requestSheetViewport(request)
                }
                release.countDown()
                fixture.await { reader ->
                    assertNull("The retired geometry failure must not require Retry", reader.sheetsError)
                    covers(reader.sheetFrame, request) && !reader.sheetsLoading
                }
                assertEquals(2, attempts.get())
            } finally { release.countDown() }
        }
    }

    @Test fun obsoleteSheetGeometryFailureReplansLatestSelection() {
        for (oom in listOf(false, true)) fixture().use { fixture ->
            val delegate = FakeWorkbook()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val geometryCalls = CopyOnWriteArrayList<Pair<Int, CancellationSignal>>()
            val session = object : DocumentSession by delegate {
                override fun sheetGeometry(index: Int, signal: CancellationSignal): SheetGeometry {
                    geometryCalls.add(index to signal)
                    if (index == 1) {
                        entered.countDown()
                        awaitRelease(release, signal)
                        signal.throwIfCanceled()
                        if (oom) throw OutOfMemoryError("Obsolete sheet geometry fixture")
                        throw IOException("Obsolete sheet geometry fixture")
                    }
                    return delegate.sheetGeometry(index, signal)
                }
            }
            fixture.open(session, fixture.file())
            val request = SheetViewport(3, 0.0, 0.0, 1.0, 512, 512)
            fixture.act { reader ->
                reader.setAppearance(ThemeSettings(mode = ReadingMode.ADAPTIVE))
                ReaderModel::class.java.getDeclaredField("previewSaved").apply { isAccessible = true; setBoolean(reader, true) }
                reader.requestSheetViewport(request)
            }
            fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, request) && !it.sheetWorkerRunning() }
            lateinit var retained: SheetFrame
            var revision = -1L
            fixture.act { reader ->
                retained = requireNotNull(reader.sheetFrame)
                assertEquals(Color.MAGENTA, retained.bitmap.getPixel(32, 32))
                revision = reader.sheetSelectionRevision
            }
            val originalCalls = delegate.requests.toList()
            val geometryCount = geometryCalls.size
            val pauses = delegate.pauses.get()
            try {
                fixture.act { it.selectSheet(1) }
                assertTrue("Old sheet geometry entered", entered.await(5, TimeUnit.SECONDS))
                delegate.color = { Color.CYAN }
                fixture.act { reader ->
                    reader.selectSheet(3)
                    assertEquals(revision + 2, reader.sheetSelectionRevision)
                    assertNull(reader.sheetGeometry)
                    assertNull(reader.sheetFrame)
                    // Queue the newest demand before releasing obsolete geometry. No later
                    // request, Retry or gesture may rescue it after the injected failure.
                    assertNull(reader.requestSheetViewport(request))
                    assertTrue(reader.sheetWorkerRunning())
                }
                assertEquals(originalCalls, delegate.requests.toList())
                release.countDown()
                fixture.await(allowError = true) { reader ->
                    reader.error != null || reader.sheetsError != null ||
                        (reader.sheetGeometry?.sheet?.index == 3 && covers(reader.sheetFrame, request) &&
                            !reader.sheetsLoading && !reader.sheetWorkerRunning())
                }
                fixture.act { reader ->
                    assertNull("Obsolete geometry must not set a document error (oom=$oom)", reader.error)
                    assertNull("Obsolete geometry must not set a sheet error (oom=$oom)", reader.sheetsError)
                    assertEquals(revision + 2, reader.sheetSelectionRevision)
                    val ready = requireNotNull(reader.sheetFrame)
                    assertNotSame(retained, ready)
                    assertEquals(1, ready.regions.size)
                    assertEquals(Color.CYAN, ready.bitmap.getPixel(32, 32))
                    assertFalse(ready.bitmap.isRecycled)
                    assertFalse(retained.bitmap.isRecycled)
                    assertEquals(Color.MAGENTA, retained.bitmap.getPixel(32, 32))
                    // These requests occur only after recovery has completed, never as rescue.
                    repeat(3) { reader.requestSheetViewport(request) }
                    assertSame(ready, reader.sheetFrame)
                    assertFalse(reader.sheetWorkerRunning())
                }
                assertEquals(listOf(request), delegate.requests.drop(originalCalls.size))
                val resumedGeometry = geometryCalls.drop(geometryCount)
                assertEquals(listOf(1, 3), resumedGeometry.map { it.first })
                assertSame("Latest geometry stays on the same worker signal",
                    resumedGeometry[0].second, resumedGeometry[1].second)
                assertFalse(resumedGeometry[0].second.isCanceled)
                assertEquals(pauses, delegate.pauses.get())
                assertEquals(1, delegate.maximumActive.get())
                assertEquals(1, delegate.workbookCalls.get())
            } finally { release.countDown() }
        }
    }

    @Test fun currentSheetGeometryOomRemainsTerminalWithoutDemandRetry() = fixture().use { fixture ->
        val delegate = FakeWorkbook()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val attempts = AtomicInteger()
        val session = object : DocumentSession by delegate {
            override fun sheetGeometry(index: Int, signal: CancellationSignal): SheetGeometry {
                if (index == 1) {
                    attempts.incrementAndGet()
                    entered.countDown()
                    awaitRelease(release, signal)
                    signal.throwIfCanceled()
                    throw OutOfMemoryError("Current sheet geometry fixture")
                }
                return delegate.sheetGeometry(index, signal)
            }
        }
        fixture.open(session, fixture.file())
        val first = SheetViewport(3, 0.0, 0.0, 1.0, 512, 512)
        val next = first.copy(sheet = 1)
        fixture.act { reader ->
            reader.setAppearance(ThemeSettings(mode = ReadingMode.ADAPTIVE))
            ReaderModel::class.java.getDeclaredField("previewSaved").apply { isAccessible = true; setBoolean(reader, true) }
            reader.requestSheetViewport(first)
        }
        fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, first) && !it.sheetWorkerRunning() }
        val originalCalls = delegate.requests.toList()
        try {
            fixture.act { reader -> reader.selectSheet(1) }
            assertTrue("Current sheet geometry entered", entered.await(5, TimeUnit.SECONDS))
            release.countDown()
            fixture.await(allowError = true) { reader ->
                reader.error == "Not enough memory." && reader.sheetsError == "Not enough memory." &&
                    !reader.sheetsLoading && !reader.sheetWorkerRunning()
            }
            fixture.act { reader ->
                assertNull(reader.sheetGeometry)
                assertNull(reader.sheetFrame)
                // No viewport yet: a presentation toggle cannot retry a geometry OOM.
                reader.toggleFrozenPanes()
                assertEquals("Not enough memory.", reader.sheetsError)
                repeat(3) { assertNull(reader.requestSheetViewport(next)) }
                // Nor may it retry once demand exists but current geometry is still absent.
                reader.toggleFrozenPanes()
                assertEquals("Not enough memory.", reader.error)
                assertEquals("Not enough memory.", reader.sheetsError)
                assertFalse(reader.sheetsLoading)
                assertFalse(reader.sheetWorkerRunning())
            }
            assertEquals("Current geometry failure must not spin", 1, attempts.get())
            assertEquals(originalCalls, delegate.requests.toList())
        } finally { release.countDown() }
    }

    @Test fun failureFromThePreviousSheetCannotPoisonTheNewSelection() {
        for (returnToOriginal in listOf(false, true)) fixture().use { fixture ->
            val session = FakeWorkbook()
            fixture.open(session, fixture.file())
            val first = SheetViewport(3, 0.0, 0.0, 1.0, 512, 512)
            val next = first.copy(sheet = if (returnToOriginal) 3 else 1, x = 512.0)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val nextEntered = CountDownLatch(1)
            val nextRelease = CountDownLatch(1)
            session.before = { request, signal ->
                if (request == first) {
                    entered.countDown(); awaitRelease(release, signal)
                    if (!returnToOriginal) throw IOException("Old sheet failed after selection changed")
                } else if (request == next) {
                    nextEntered.countDown(); awaitRelease(nextRelease, signal)
                }
            }
            var revision = -1L
            try {
                fixture.act { it.requestSheetViewport(first) }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                fixture.act {
                    revision = it.sheetSelectionRevision
                    it.selectSheet(1)
                    if (returnToOriginal) it.selectSheet(3)
                    it.updateSheetPosition(SheetPosition(3, 200.0, 100.0), it.documentId, revision)
                    assertNull(it.requestSheetViewport(first, it.documentId, revision))
                    assertEquals(SheetPosition(next.sheet), it.sheetPosition)
                    it.requestSheetViewport(next)
                    assertNull(it.sheetFrame)
                }
                release.countDown()
                assertTrue(nextEntered.await(5, TimeUnit.SECONDS))
                fixture.act { assertNull(it.sheetFrame); assertNull(it.sheetsError) }
                if (returnToOriginal) assertTrue("Old-position pixels must be discarded even after returning to that sheet",
                    session.images.single().isRecycled)
                nextRelease.countDown()
                fixture.await { assertNull(it.sheetsError); it.sheetFrame?.viewport == next && !it.sheetsLoading }
                fixture.act {
                    assertEquals(next.sheet, it.sheetGeometry!!.sheet.index)
                    assertEquals(next.sheet, it.sheetPosition.sheet)
                    val ready = requireNotNull(it.sheetFrame)
                    assertNull("Old revision cannot receive the new selection's ready frame",
                        it.requestSheetViewport(next, it.documentId, revision))
                    assertSame(ready, it.sheetFrame)
                }
                assertEquals(listOf(first, next), session.requests.toList())
                assertEquals(1, session.maximumActive.get())
            } finally { release.countDown(); nextRelease.countDown() }
        }
    }

    @Test fun switchingAwayAndBackRejectsStaleMotionAndCopy() = fixture().use { fixture ->
        val session = FakeWorkbook()
        fixture.open(session, fixture.file())
        val range = SheetCellRange(3, 0, 0, 0, 0)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val result = CompletableDeferred<Result<String?>>()
        var revision = 0L
        session.beforeText = { _, _ ->
            entered.countDown()
            // The worker may finish after cancellation; publication must still be rejected.
            assertTrue(release.await(5, TimeUnit.SECONDS))
        }
        try {
            fixture.act { reader ->
                revision = reader.sheetSelectionRevision
                reader.viewModelScope.launch {
                    result.complete(runCatching { reader.sheetSelectionText(range) })
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            fixture.act { reader ->
                reader.selectSheet(1)
                reader.selectSheet(3)
                reader.updateSheetPosition(SheetPosition(3, 300.0, 400.0), reader.documentId, revision)
                reader.requestSheetViewport(SheetViewport(3, 512.0, 512.0, 1.0, 512, 512), reader.documentId, revision)
                assertEquals(SheetPosition(3), reader.sheetPosition)
            }
            release.countDown()
            val cancelled = runBlocking { withTimeout(5_000) { result.await() } }
            if (cancelled.isFailure) assertTrue(cancelled.exceptionOrNull() is android.os.OperationCanceledException ||
                cancelled.exceptionOrNull() is kotlinx.coroutines.CancellationException)
            else assertNull(cancelled.getOrThrow())
            session.beforeText = { _, _ -> }
            val fresh = CompletableDeferred<String?>()
            val stale = CompletableDeferred<String?>()
            fixture.act { reader -> reader.viewModelScope.launch {
                stale.complete(reader.sheetSelectionText(range, reader.documentId, revision))
                fresh.complete(reader.sheetSelectionText(range))
            } }
            runBlocking { withTimeout(5_000) {
                assertNull(stale.await())
                assertEquals("Sheet 3 text", fresh.await())
            } }
            assertEquals(listOf(range, range), session.textRequests.toList())
            assertTrue(session.requests.isEmpty())
        } finally { release.countDown() }
    }

    @Test fun backgroundCancellationDropsLatePixelsAndPausesOffTheMainThread() = fixture().use { fixture ->
        val session = FakeWorkbook()
        fixture.open(session, fixture.file())
        val request = SheetViewport(3, 512.0, 1024.0, 1.0, 512, 512)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        session.before = { _, signal ->
            entered.countDown()
            while (!release.await(10, TimeUnit.MILLISECONDS)) {
                if (signal.isCanceled) { cancelled.countDown(); break }
            }
            // A native call can finish just after cancellation. The model must discard its result.
        }
        try {
            fixture.act { it.requestSheetViewport(request) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            fixture.act { it.setAppVisible(false) }
            assertTrue(cancelled.await(5, TimeUnit.SECONDS))
            fixture.await { session.images.size == 1 && session.images.single().isRecycled && session.pauses.get() > 0 }
            fixture.act { assertNull(it.sheetFrame); assertFalse(it.sheetsLoading); assertNull(it.sheetsError) }
            assertFalse("Session shutdown must not block the UI thread", session.pausedOnMain.get())
            session.before = { _, _ -> }
            fixture.act { it.setAppVisible(true) }
            fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, request) && !it.sheetsLoading }
            assertEquals(2, session.requests.size)
        } finally { release.countDown() }

        fixture.await { !it.sheetWorkerRunning() }
        val pause = ReaderModel::class.java.getDeclaredField("sheetPause").apply { isAccessible = true }
        val suspended = request.copy(x = 1024.0)
        val newest = request.copy(x = 1536.0, width = 1024)
        val resume = CompletableDeferred<Unit>()
        val cancelBeforeResume = CompletableDeferred<Unit>()
        try {
            fixture.act { reader ->
                ReaderModel::class.java.getDeclaredField("previewSaved").apply { isAccessible = true; setBoolean(reader, true) }
                pause.set(reader, resume)
                reader.requestSheetViewport(suspended)
                assertTrue(reader.sheetWorkerRunning())
                reader.requestSheetViewport(newest)
                assertEquals("Neither demand may render until the pause is released", listOf(request, request), session.requests.toList())
                resume.complete(Unit)
            }
            fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, newest) && !it.sheetWorkerRunning() }
            val expected = listOf(request, request, newest)
            assertEquals("Resuming must render only the latest viewport and envelope", expected, session.requests.toList())

            val pausesBeforeCancellation = session.pauses.get()
            lateinit var ready: SheetFrame
            fixture.act { reader ->
                ready = requireNotNull(reader.sheetFrame)
                pause.set(reader, cancelBeforeResume)
                reader.requestSheetViewport(suspended)
                assertTrue(reader.sheetWorkerRunning())
                reader.setAppVisible(false)
                cancelBeforeResume.complete(Unit)
                assertSame("Releasing an already cancelled startup cannot publish", ready, reader.sheetFrame)
                assertTrue(ready.regions.none { it.bitmap.isRecycled })
            }
            fixture.await { session.pauses.get() > pausesBeforeCancellation && !it.sheetWorkerRunning() && !it.sheetsLoading }
            assertEquals(expected, session.requests.toList())
            fixture.act { assertSame(ready, it.sheetFrame); assertTrue(ready.regions.none { raster -> raster.bitmap.isRecycled }) }
        } finally {
            resume.complete(Unit)
            cancelBeforeResume.complete(Unit)
        }
    }

    @Test fun coalescedSheetRoundTripReissuesDemandThroughMountedRoute() = fixture().use { fixture ->
        val session = FakeWorkbook()
        fixture.open(session, fixture.file())
        fixture.act { reader ->
            reader.setAppearance(ThemeSettings(mode = ReadingMode.ADAPTIVE))
            // As in the adjacent mounted-route test, keep optional cover work separate.
            ReaderModel::class.java.getDeclaredField("previewSaved").apply {
                isAccessible = true; setBoolean(reader, true)
            }
        }
        launchReaderTestActivity().use { scenario ->
            lateinit var route: NativeReaderDocumentRoute
            var routeReady = false
            fun worksheet(view: View): NativeWorksheetView? {
                if (view is NativeWorksheetView) return view
                if (view is ViewGroup) for (index in 0 until view.childCount)
                    worksheet(view.getChildAt(index))?.let { return it }
                return null
            }
            fun drawnPixels(color: Int): Int {
                val view = requireNotNull(worksheet(route.view))
                val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                return try {
                    view.draw(Canvas(image))
                    val pixels = IntArray(image.width * image.height)
                    image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
                    pixels.count { it == color }
                } finally { image.recycle() }
            }
            try {
                scenario.onActivity { activity ->
                    route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                    routeReady = true
                    activity.setContentView(route.view, ViewGroup.LayoutParams(480, 640))
                    route.bind(true)
                }
                fixture.await { reader ->
                    route.bind(true)
                    assertNull(reader.sheetsError)
                    reader.sheetFrame != null && !reader.sheetsLoading && !reader.sheetWorkerRunning()
                }
                lateinit var original: SheetFrame
                lateinit var initialRequests: List<SheetViewport>
                var previousRevision = -1L
                var initialWidth = 0
                var initialHeight = 0
                fixture.act { reader ->
                    original = requireNotNull(reader.sheetFrame)
                    initialRequests = session.requests.toList()
                    assertTrue(initialRequests.isNotEmpty())
                    assertTrue(initialRequests.all { it.sheet == 3 })
                    assertEquals(SheetPosition(3), reader.sheetPosition)
                    previousRevision = reader.sheetSelectionRevision
                    val view = requireNotNull(worksheet(route.view))
                    initialWidth = view.width; initialHeight = view.height
                    assertTrue(drawnPixels(Color.MAGENTA) > 1000)
                    repeat(4) { route.bind(true) }
                    assertSame(original, reader.sheetFrame)
                    assertEquals(initialRequests, session.requests.toList())

                    session.color = { Color.CYAN }
                    // Both selections happen in one Main turn. The mounted host sees only
                    // final A, so document/sheet/pose/body keys alone cannot identify it.
                    reader.selectSheet(1)
                    reader.selectSheet(3)
                    assertEquals(previousRevision + 2, reader.sheetSelectionRevision)
                    assertEquals(SheetPosition(3), reader.sheetPosition)
                    assertNull(reader.sheetFrame)
                    route.bind(true)
                    assertEquals(0, drawnPixels(Color.MAGENTA))
                }
                // Only ordinary route binding supplies demand: no explicit viewport request,
                // pan, resize, Retry, or selection change rescues the final A selection.
                fixture.await { reader ->
                    route.bind(true)
                    assertNull(reader.sheetsError)
                    reader.sheetGeometry?.sheet?.index == 3 && reader.sheetFrame != null &&
                        !reader.sheetsLoading && !reader.sheetWorkerRunning()
                }
                fixture.act { reader ->
                    val current = requireNotNull(reader.sheetFrame)
                    val view = requireNotNull(worksheet(route.view))
                    assertEquals(previousRevision + 2, reader.sheetSelectionRevision)
                    assertEquals(SheetPosition(3), reader.sheetPosition)
                    assertEquals(initialWidth, view.width)
                    assertEquals(initialHeight, view.height)
                    assertNotSame("New selection must not borrow the discarded owner's frame", original, current)
                    assertTrue(current.regions.all { it.viewport.sheet == 3 && !it.bitmap.isRecycled })
                    assertEquals("Final ready coverage keeps the original numerical viewport",
                        original.regions.map { it.viewport }.toSet(), current.regions.map { it.viewport }.toSet())
                    assertTrue(current.regions.all {
                        it.bitmap.getPixel(it.bitmap.width / 2, it.bitmap.height / 2) == Color.CYAN
                    })
                    assertTrue(original.regions.none { it.bitmap.isRecycled })
                    assertTrue("The real host/view paints the new selection's pixels", drawnPixels(Color.CYAN) > 1000)
                    assertEquals(0, drawnPixels(Color.MAGENTA))
                    val freshRequests = session.requests.drop(initialRequests.size)
                    assertTrue("New selection requires fresh supply without a gesture", freshRequests.isNotEmpty())
                    assertTrue("Only the final sheet may receive fresh raster work", freshRequests.all { it.sheet == 3 })
                    val calls = session.requests.toList()
                    repeat(4) { route.bind(true) }
                    assertSame(current, reader.sheetFrame)
                    assertEquals("Same-revision rebinds must not rerender", calls, session.requests.toList())
                    assertFalse(reader.sheetWorkerRunning())
                    assertEquals(1, session.maximumActive.get())
                    assertEquals(1, session.workbookCalls.get())
                }
            } finally {
                scenario.onActivity { if (routeReady) route.dispose() }
            }
        }
    }

    @Test fun obsoleteZoomOomKeepsRoutePixelsAndCannotBlockLatestScaleOrNextSheet() = fixture().use { fixture ->
        val session = FakeWorkbook()
        fixture.open(session, fixture.file())
        fixture.act { reader ->
            reader.setAppearance(ThemeSettings(mode = ReadingMode.ADAPTIVE))
            ReaderModel::class.java.getDeclaredField("previewSaved").apply {
                isAccessible = true; setBoolean(reader, true)
            }
        }
        val oldEntered = CountDownLatch(1)
        val oldRelease = CountDownLatch(1)
        val latestEntered = CountDownLatch(1)
        val latestRelease = CountDownLatch(1)
        val staleSheetEntered = CountDownLatch(1)
        val staleSheetRelease = CountDownLatch(1)
        val nextSheetEntered = CountDownLatch(1)
        val nextSheetRelease = CountDownLatch(1)
        launchReaderTestActivity().use { scenario ->
            lateinit var route: NativeReaderDocumentRoute
            var routeReady = false
            fun worksheet(view: View): NativeWorksheetView? {
                if (view is NativeWorksheetView) return view
                if (view is ViewGroup) for (index in 0 until view.childCount)
                    worksheet(view.getChildAt(index))?.let { return it }
                return null
            }
            fun drawnPixels(color: Int): Int {
                val view = requireNotNull(worksheet(route.view))
                val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                return try {
                    view.draw(Canvas(image))
                    val pixels = IntArray(image.width * image.height)
                    image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
                    pixels.count { it == color }
                } finally { image.recycle() }
            }
            try {
                scenario.onActivity { activity ->
                    val density = activity.resources.displayMetrics.density.toDouble()
                    val oldScale = worksheetScale(2f, density)
                    val latestScale = worksheetScale(3f, density)
                    val staleSheetScale = worksheetScale(4f, density)
                    session.color = { request -> when {
                        request.sheet == 1 -> Color.GREEN
                        request.scale == latestScale -> Color.CYAN
                        else -> Color.MAGENTA
                    } }
                    session.before = { request, signal -> when {
                        request.sheet == 1 -> { nextSheetEntered.countDown(); awaitRelease(nextSheetRelease, signal) }
                        request.scale == oldScale -> {
                            oldEntered.countDown(); awaitRelease(oldRelease, signal)
                            throw OutOfMemoryError("Obsolete scale fixture")
                        }
                        request.scale == latestScale -> { latestEntered.countDown(); awaitRelease(latestRelease, signal) }
                        request.scale == staleSheetScale -> { staleSheetEntered.countDown(); awaitRelease(staleSheetRelease, signal) }
                        else -> Unit
                    } }
                    route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                    routeReady = true
                    activity.setContentView(route.view, ViewGroup.LayoutParams(480, 640))
                    route.bind(true)
                }
                fixture.await { reader ->
                    route.bind(true)
                    reader.sheetFrame != null && !reader.sheetsLoading
                }
                lateinit var ready: SheetFrame
                fixture.act { reader ->
                    ready = requireNotNull(reader.sheetFrame)
                    route.bind(true)
                    assertTrue("The real route paints its ready model frame", drawnPixels(Color.MAGENTA) > 1000)
                    reader.updateSheetPosition(reader.sheetPosition.copy(zoom = 2f)); reader.flushDocumentState()
                    route.bind(true)
                }
                assertTrue(oldEntered.await(5, TimeUnit.SECONDS))
                fixture.act { reader ->
                    reader.updateSheetPosition(reader.sheetPosition.copy(zoom = 3f)); reader.flushDocumentState()
                    route.bind(true)
                    assertSame(ready, reader.sheetFrame)
                    assertTrue("Pending zoom keeps drawable content", drawnPixels(Color.MAGENTA) > 1000)
                }
                oldRelease.countDown()
                assertTrue("Latest scale must start without another gesture or Retry after obsolete OOM",
                    latestEntered.await(5, TimeUnit.SECONDS))
                fixture.act { reader ->
                    assertNull(reader.sheetsError)
                    assertSame(ready, reader.sheetFrame)
                    assertTrue(reader.sheetsLoading)
                    route.bind(true)
                    assertTrue("Host rebind must not blank retained pixels", drawnPixels(Color.MAGENTA) > 1000)
                    assertTrue(ready.regions.none { it.bitmap.isRecycled })
                }
                latestRelease.countDown()
                fixture.await { reader ->
                    route.bind(true)
                    val scale = worksheetScale(3f, requireNotNull(worksheet(route.view)).resources.displayMetrics.density.toDouble())
                    !reader.sheetsLoading && reader.sheetFrame?.regions?.all { it.viewport.scale == scale } == true
                }
                fixture.act { reader ->
                    assertNull(reader.sheetsError)
                    assertTrue(drawnPixels(Color.CYAN) > 1000)
                    reader.updateSheetPosition(reader.sheetPosition.copy(zoom = 4f)); reader.flushDocumentState()
                    route.bind(true)
                }
                assertTrue(staleSheetEntered.await(5, TimeUnit.SECONDS))
                var staleRevision = -1L
                fixture.act { reader ->
                    staleRevision = reader.sheetSelectionRevision
                    reader.selectSheet(1)
                    route.bind(true)
                    assertNull("A new sheet must invalidate the old owner's frame", reader.sheetFrame)
                    assertEquals(0, drawnPixels(Color.CYAN))
                    assertEquals(0, drawnPixels(Color.MAGENTA))
                }
                val staleImageIndex = session.images.size
                staleSheetRelease.countDown()
                fixture.await { reader ->
                    route.bind(true)
                    reader.sheetGeometry?.sheet?.index == 1 && nextSheetEntered.count == 0L
                }
                fixture.act { reader ->
                    assertNull(reader.sheetFrame)
                    assertNull(reader.sheetsError)
                    assertTrue("Late old-owner raster is discarded", session.images[staleImageIndex].isRecycled)
                    assertEquals(0, drawnPixels(Color.MAGENTA))
                }
                nextSheetRelease.countDown()
                fixture.await { reader -> route.bind(true); reader.sheetFrame?.viewport?.sheet == 1 && !reader.sheetsLoading }
                fixture.act { reader ->
                    val frame = requireNotNull(reader.sheetFrame)
                    assertTrue(drawnPixels(Color.GREEN) > 1000)
                    assertTrue(frame.regions.all { it.viewport.sheet == 1 && !it.bitmap.isRecycled })
                    assertNull(reader.requestSheetViewport(frame.viewport, reader.documentId, staleRevision))
                    assertSame(frame, reader.sheetFrame)
                }
                assertEquals("Replanning keeps one serial renderer", 1, session.maximumActive.get())
                assertEquals("No workbook restart is needed", 1, session.workbookCalls.get())
            } finally {
                oldRelease.countDown(); latestRelease.countDown()
                staleSheetRelease.countDown(); nextSheetRelease.countDown()
                scenario.onActivity { if (routeReady) route.dispose() }
            }
        }
    }

    @Test fun currentRequiredOomStillStopsAndDoesNotRetryTheSameViewport() = fixture().use { fixture ->
        val session = FakeWorkbook()
        fixture.open(session, fixture.file())
        val first = SheetViewport(3, 0.0, 0.0, 1.0, 512, 512)
        val failing = first.copy(scale = 2.0)
        fixture.act { reader ->
            ReaderModel::class.java.getDeclaredField("previewSaved").apply { isAccessible = true; setBoolean(reader, true) }
            reader.requestSheetViewport(first)
        }
        fixture.await { covers(it.sheetFrame, first) && !it.sheetsLoading }
        lateinit var ready: SheetFrame
        fixture.act { ready = requireNotNull(it.sheetFrame) }
        session.before = { request, _ -> if (request == failing) throw OutOfMemoryError("Current scale fixture") }
        fixture.act { it.requestSheetViewport(failing) }
        fixture.await(allowError = true) { it.sheetsError == "Not enough memory." && !it.sheetsLoading }
        fixture.act { reader ->
            repeat(3) { reader.requestSheetViewport(failing) }
            assertSame(ready, reader.sheetFrame)
            assertEquals("Not enough memory.", reader.sheetsError)
            assertFalse(reader.sheetsLoading)
        }
        assertEquals(listOf(first, failing), session.requests.toList())
        assertTrue(ready.regions.none { it.bitmap.isRecycled })
    }

    @Test fun interruptedZoomKeepsPublishedTilesIndexedButTrimsUnpublishedHistory() = fixture().use { fixture ->
        val session = FakeWorkbook()
        fixture.open(session, fixture.file())
        val first = SheetViewport(3, 0.0, 0.0, 1.0, 1024, 512)
        val history = first.copy(x = 2048.0, width = 512)
        val zoom = first.copy(scale = 2.0)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        fixture.act { reader ->
            reader.setAppearance(ThemeSettings(mode = ReadingMode.ADAPTIVE))
            ReaderModel::class.java.getDeclaredField("previewSaved").apply { isAccessible = true; setBoolean(reader, true) }
            // Six retained slots after the largest patch's three-buffer reservation.
            ReaderModel::class.java.getDeclaredField("sheetRegionBudget\$delegate").apply {
                isAccessible = true; set(reader, lazyOf(12L * WORKSHEET_TILE_BYTES))
            }
            reader.requestSheetViewport(history)
        }
        fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, history) && !it.sheetWorkerRunning() }
        fixture.act { it.requestSheetViewport(first) }
        fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, first) && !it.sheetWorkerRunning() }
        lateinit var ready: SheetFrame
        fixture.act { ready = requireNotNull(it.sheetFrame); assertEquals(2, ready.regions.size) }
        session.before = { request, signal ->
            if (request == zoom) {
                entered.countDown()
                try { awaitRelease(release, signal) } finally { cancelled.countDown() }
            }
        }
        try {
            fixture.act { it.requestSheetViewport(zoom) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            fixture.act { reader ->
                assertSame(ready, reader.sheetFrame)
                reader.setAppVisible(false) // Real trim/cancel path while the old scale is published.
                assertSame(ready, reader.sheetFrame)
            }
            assertTrue(cancelled.await(5, TimeUnit.SECONDS))
            fixture.await { session.pauses.get() > 0 && !it.sheetWorkerRunning() }
            session.before = { _, _ -> }
            release.countDown()
            fixture.act { reader ->
                reader.requestSheetViewport(first)
                reader.setAppVisible(true)
                assertFalse("Returning to already published pixels needs no render", reader.sheetsLoading)
            }
            fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, first) && !it.sheetWorkerRunning() }
            fixture.act { reader ->
                repeat(4) {
                    reader.requestSheetViewport(first)
                    val reused = requireNotNull(reader.sheetFrame)
                    for (raster in ready.regions) {
                        val actual = reused.regions.single { it.viewport == raster.viewport }
                        assertSame("Every original tile, not just the primary, must be reused", raster.bitmap, actual.bitmap)
                        assertFalse(actual.bitmap.isRecycled)
                        assertEquals(Color.MAGENTA, actual.bitmap.getPixel(32, 32))
                    }
                    assertFalse(reader.sheetsLoading)
                }
            }
            assertEquals("No duplicate first-range render after trim", listOf(history, first, zoom), session.requests.toList())
            // A completed zoom and its reverse also retain original tiles within the same budget.
            fixture.act { it.requestSheetViewport(zoom) }
            fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, zoom) && !it.sheetWorkerRunning() }
            fixture.act { reader ->
                reader.requestSheetViewport(first)
                assertFalse(reader.sheetsLoading)
                ready.regions.forEach { raster -> assertSame(raster.bitmap,
                    requireNotNull(reader.sheetFrame).regions.single { it.viewport == raster.viewport }.bitmap) }
            }
            assertEquals(listOf(history, first, zoom, zoom), session.requests.toList())
            // Trimming must still evict unpresented history; its range must render again.
            fixture.act { it.requestSheetViewport(history) }
            fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, history) && !it.sheetWorkerRunning() }
            assertEquals(listOf(history, first, zoom, zoom, history), session.requests.toList())
            assertEquals(1, session.maximumActive.get())
            assertFalse(session.pausedOnMain.get())
        } finally { release.countDown() }
    }

    @Test fun worksheetFramePublicationNotifiesWithItsOwnAppearanceAndRetainsOutgoingPixels() = fixture().use { fixture ->
        val session = FakeWorkbook()
        fixture.open(session, fixture.file())
        val viewport = SheetViewport(3, 0.0, 0.0, 1.0, 512, 512)
        val dark = ThemeSettings(mode = ReadingMode.ADAPTIVE)
        val contrast = ThemeSettings(mode = ReadingMode.HIGH_CONTRAST)
        val appearance = ReaderModel::class.java.getDeclaredField("sheetFrameAppearance").apply { isAccessible = true }
        val observed = ArrayList<Triple<ThemeSettings, ThemeSettings?, Int>>()
        var expected = dark
        var last: SheetFrame? = null
        var observer: Job? = null
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            fixture.act { reader ->
                ReaderModel::class.java.getDeclaredField("previewSaved").apply { isAccessible = true; setBoolean(reader, true) }
                observer = reader.viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    reader.changes.collect {
                        val frame = reader.sheetFrame
                        if (frame != null && frame !== last) {
                            assertEquals(Looper.getMainLooper(), Looper.myLooper())
                            observed.add(Triple(expected, appearance.get(reader) as? ThemeSettings, frame.bitmap.getPixel(32, 32)))
                            last = frame
                        }
                    }
                }
                reader.setAppearance(dark)
                reader.requestSheetViewport(viewport)
            }
            fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, viewport) && !it.sheetWorkerRunning() }
            lateinit var outgoing: SheetFrame
            fixture.act { outgoing = requireNotNull(it.sheetFrame) }
            session.before = { _, signal -> entered.countDown(); awaitRelease(release, signal) }
            session.color = { Color.CYAN }
            fixture.act { reader -> expected = contrast; reader.setAppearance(contrast) }
            assertTrue("Changed-appearance rendering must enter the controlled worker", entered.await(5, TimeUnit.SECONDS))
            fixture.act { reader ->
                assertSame("Do not blank or discard readable outgoing pixels", outgoing, reader.sheetFrame)
                assertEquals("Retained pixels keep their actual old appearance", dark, appearance.get(reader))
                assertEquals(Color.MAGENTA, outgoing.bitmap.getPixel(32, 32))
                assertFalse(outgoing.bitmap.isRecycled)
            }
            release.countDown()
            fixture.await { assertNull(it.sheetsError); it.sheetFrame !== outgoing && covers(it.sheetFrame, viewport) && !it.sheetWorkerRunning() }
            fixture.act { reader ->
                assertEquals("Both new-frame notifications must be observed", 2, observed.size)
                assertEquals(listOf(dark, contrast), observed.map { it.first })
                assertTrue("New frame notified observers before its own appearance was published", observed.all { it.first == it.second })
                assertEquals(listOf(Color.MAGENTA, Color.CYAN), observed.map { it.third })
                assertEquals(contrast, appearance.get(reader))
                assertFalse(outgoing.bitmap.isRecycled)
            }
            assertEquals(1, session.maximumActive.get())
        } finally { release.countDown(); observer?.cancel() }
    }

    @Test fun retainedTilesCannotSatisfyChangedAppearanceOrSheetOwner() = fixture().use { fixture ->
        val session = FakeWorkbook()
        fixture.open(session, fixture.file())
        val first = SheetViewport(3, 0.0, 0.0, 1.0, 512, 512)
        fixture.act { reader ->
            reader.setAppearance(ThemeSettings(mode = ReadingMode.ADAPTIVE))
            ReaderModel::class.java.getDeclaredField("previewSaved").apply { isAccessible = true; setBoolean(reader, true) }
            reader.requestSheetViewport(first)
        }
        fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, first) && !it.sheetWorkerRunning() }
        lateinit var original: Bitmap
        var revision = 0L
        fixture.act { reader ->
            original = requireNotNull(reader.sheetFrame).bitmap
            revision = reader.sheetSelectionRevision
            reader.setAppVisible(false)
            // The old cache entry remains, but its appearance must not satisfy the new demand.
            reader.setAppearance(ThemeSettings(mode = ReadingMode.HIGH_CONTRAST))
        }
        fixture.await { session.pauses.get() > 0 && !it.sheetWorkerRunning() }
        session.color = { Color.CYAN }
        fixture.act { it.setAppVisible(true) }
        fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, first) && !it.sheetWorkerRunning() }
        fixture.act { reader ->
            assertNotSame(original, requireNotNull(reader.sheetFrame).bitmap)
            assertEquals(Color.CYAN, requireNotNull(reader.sheetFrame).bitmap.getPixel(32, 32))
            reader.requestWithSheetStartupCallback(first.copy(x = 512.0)) { reader.selectSheet(1) }
            assertNull("A new sheet explicitly invalidates the old frame", reader.sheetFrame)
            assertNull(reader.requestSheetViewport(first, revision = revision))
        }
        fixture.await { it.sheetGeometry?.sheet?.index == 1 && !it.sheetWorkerRunning() }
        assertEquals("The selected-sheet callback must reject the already prepared old-sheet patch",
            listOf(first, first), session.requests.toList())
        fixture.act { it.selectSheet(3); assertNull(it.sheetFrame) }
        fixture.await { it.sheetGeometry?.sheet?.index == 3 && !it.sheetWorkerRunning() }
        session.color = { Color.GREEN }
        fixture.act { reader ->
            assertNull("Even a returned sheet rejects the old selection owner",
                reader.requestSheetViewport(first, revision = revision))
            reader.requestSheetViewport(first)
        }
        fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, first) && !it.sheetWorkerRunning() }
        fixture.act { assertEquals(Color.GREEN, requireNotNull(it.sheetFrame).bitmap.getPixel(32, 32)) }
        assertEquals(listOf(first, first, first), session.requests.toList())
        assertFalse(original.isRecycled)
        assertEquals(1, session.maximumActive.get())
    }

    @Test fun zoomKeepsTheReadyFrameThroughObsoleteWorkPartialTilesAndPause() = fixture().use { fixture ->
        val session = FakeWorkbook()
        fixture.open(session, fixture.file())
        val first = SheetViewport(3, 0.0, 0.0, 1.0, 512, 512)
        val oldBusy = first.copy(x = 512.0)
        val zoom = first.copy(scale = 2.0, width = 768)
        val zoomSecondPatch = zoom.copy(x = 256.0, width = 512)
        val oldEntered = CountDownLatch(1)
        val oldRelease = CountDownLatch(1)
        val zoomEntered = CountDownLatch(1)
        val zoomRelease = CountDownLatch(1)
        try {
            fixture.act { reader ->
                ReaderModel::class.java.getDeclaredField("previewSaved").apply {
                    isAccessible = true; setBoolean(reader, true)
                }
                reader.requestSheetViewport(first)
            }
            fixture.await { it.sheetFrame?.viewport == first && !it.sheetsLoading }
            lateinit var ready: Bitmap
            fixture.act { ready = requireNotNull(it.sheetFrame).bitmap }
            session.before = { request, signal ->
                when (request) {
                    oldBusy -> { oldEntered.countDown(); awaitRelease(oldRelease, signal) }
                    zoomSecondPatch -> { zoomEntered.countDown(); awaitRelease(zoomRelease, signal) }
                    else -> Unit
                }
            }
            fixture.act { it.requestSheetViewport(oldBusy) }
            assertTrue(oldEntered.await(5, TimeUnit.SECONDS))
            fixture.act { it.requestSheetViewport(zoom) }
            oldRelease.countDown()
            assertTrue(zoomEntered.await(5, TimeUnit.SECONDS))
            fixture.act {
                assertSame("An incomplete zoom must keep the ready old-scale frame", ready, it.sheetFrame?.bitmap)
                assertFalse(covers(it.sheetFrame, zoom))
                assertTrue(it.sheetsLoading)
            }
            assertTrue("The obsolete old-scale completion releases its unaccepted pixels", session.images[1].isRecycled)
            fixture.act { it.setAppVisible(false) }
            fixture.await { !it.sheetsLoading && session.pauses.get() > 0 && !it.sheetWorkerRunning() }
            fixture.act { assertSame(ready, it.sheetFrame?.bitmap); assertFalse(ready.isRecycled) }
            session.before = { _, _ -> }
            zoomRelease.countDown()
            fixture.act { reader ->
                reader.requestSheetViewport(first)
                reader.setAppVisible(true)
                assertSame(ready, reader.sheetFrame?.bitmap)
                assertFalse("Partial zoom trim must retain the original range's lookup", reader.sheetsLoading)
            }
            fixture.await { covers(it.sheetFrame, first) && !it.sheetWorkerRunning() }
            assertEquals(1, session.requests.count { it == first })
            fixture.act { it.requestSheetViewport(zoom) }
            fixture.await { assertNull(it.sheetsError); covers(it.sheetFrame, zoom) && !it.sheetsLoading }
            assertEquals("The accepted first zoom tile is still cached after pause and reversal",
                1, session.requests.count { it == zoom.copy(width = 512) })
            fixture.act { assertTrue(requireNotNull(it.sheetFrame).regions.none { region -> region.bitmap.isRecycled }) }
            assertEquals(1, session.maximumActive.get())
        } finally { oldRelease.countDown(); zoomRelease.countDown() }
    }

    @Test fun sheetPanAndZoomFollowTheHashAcrossAliasesAndModelRecreation() = fixture().use { fixture ->
        val file = fixture.file()
        val alias = File(fixture.context.root, "renamed.xlsx").also { file.copyTo(it) }
        val position = SheetPosition(3, 1_234_567.125, 29_000_000.125, 2.25f)
        fixture.open(FakeWorkbook(), file)
        var hash = ""
        var identity = 0L
        fixture.act {
            hash = requireNotNull(it.documentHash); identity = it.documentId
            it.updateSheetPosition(position); it.flushDocumentState()
        }
        fixture.stateBarrier()
        assertEquals(position, fixture.store.get(hash)!!.state.sheetPosition)
        fixture.open(FakeWorkbook(), alias)
        val freshRequest = SheetViewport(3, 0.0, 0.0, 1.0, 512, 512)
        fixture.act { it.requestSheetViewport(freshRequest) }
        fixture.await { covers(it.sheetFrame, freshRequest) && !it.sheetsLoading }
        fixture.act {
            assertEquals(hash, it.documentHash); assertEquals(position, it.sheetPosition)
            it.updateSheetPosition(SheetPosition(1), identity)
            it.selectSheet(1, identity)
            val ready = requireNotNull(it.sheetFrame)
            assertNull("An old document owner cannot receive replacement pixels",
                it.requestSheetViewport(freshRequest, identity))
            assertSame(ready, it.sheetFrame)
            assertEquals(position, it.sheetPosition)
        }
        fixture.launch(width = 0)
        fixture.open(FakeWorkbook(), alias)
        fixture.act { assertEquals(position, it.sheetPosition); assertEquals(hash, it.documentHash) }
        fixture.act { it.choosePageView(true) }
        fixture.await { it.horizontalPages && it.info?.pageCount == 2 && !it.sheetsLoading }
        fixture.act { it.chooseTextView() }
        fixture.await { it.textMode && it.text != null && !it.textLoading }
        fixture.stateBarrier()
        assertTrue(fixture.store.get(hash)!!.state.horizontalPages)
        assertEquals(DocumentViewMode.TEXT, fixture.store.get(hash)!!.state.mode)
        fixture.launch(width = 0)
        val reopened = FakeWorkbook()
        fixture.open(reopened, alias, awaitSheet = false)
        fixture.await { it.textMode && it.text != null && !it.textLoading }
        fixture.act {
            assertEquals(hash, it.documentHash)
            assertEquals(position, it.sheetPosition)
            assertTrue("Text retains its saved Present return view", it.horizontalPages)
            assertEquals("Restoring Text must not resolve print pages", 0, it.info!!.pageCount)
            assertEquals(0, reopened.printInfoCalls.get())
            it.choosePageView(it.horizontalPages)
        }
        fixture.await { !it.textMode && it.horizontalPages && it.info?.pageCount == 2 && !it.sheetsLoading }
        assertEquals("Returning to Present resolves its deferred print layout once", 1, reopened.printInfoCalls.get())
    }

    @Test fun textAndBackgroundOpenReleaseResidentWorkbooksWithoutStartingGridWork() {
        for (savedText in listOf(true, false)) fixture().use { fixture ->
            val session = FakeWorkbook()
            val file = fixture.file()
            if (savedText) {
                val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString()
                fixture.store.open(hash, DocumentMetadata(file.name, session.info.mimeType, file.length(), Uri.fromFile(file).toString()),
                    DocumentState(mode = DocumentViewMode.TEXT))
            } else fixture.act { it.setAppVisible(false) }
            fixture.open(session, file, awaitSheet = false)
            fixture.await { session.pauses.get() > 0 && (!savedText || it.text != null) }
            fixture.act { assertNull(it.sheetFrame); assertFalse(it.sheetsLoading) }
            assertFalse(session.pausedOnMain.get())
            assertEquals(0, session.workbookCalls.get())
            assertTrue(session.requests.isEmpty())
        }
    }

    @Test fun resizedVisibleExportClampsPixelsWithoutReplacingTheSavedSheetAnchor() = fixture().use { fixture ->
        val session = FakeWorkbook()
        fixture.open(session, fixture.file())
        val size = WorksheetSize(800f, 600f)
        val density = 2f
        val requested = SheetPosition(3, 1_966_080.0 - 100.0, 29_360_128.0 - 100.0)
        val destination = File(fixture.context.root, "resized-sheet.png")
        var hash = ""
        fixture.act {
            hash = requireNotNull(it.documentHash)
            it.updateSheetPosition(requested)
            it.updateSheetViewport(size, density)
            it.flushDocumentState()
            assertNotNull(it.prepareExport(ReaderModel.ExportKind.IMAGE))
            it.export(Uri.fromFile(destination))
        }
        fixture.await { !it.exporting && it.notice == "Export saved." }
        fixture.stateBarrier()
        val exported = session.requests.last()
        assertEquals(1_966_080.0 - 400.0, exported.x, 0.0)
        assertEquals(29_360_128.0 - 300.0, exported.y, 0.0)
        assertEquals(800, exported.width); assertEquals(600, exported.height)
        assertEquals(2.0, exported.scale, 0.0)
        fixture.act { assertEquals(requested, it.sheetPosition) }
        assertEquals(requested, fixture.store.get(hash)!!.state.sheetPosition)
    }

    @Test fun visibleSheetPngKeepsPreparedPanesSheetAndAppearanceAcrossPickerChanges() = fixture().use { fixture ->
        val delegate = FakeWorkbook(frozenRows = 40, frozenColumns = 1)
        val blue = Color.rgb(38, 70, 83)
        delegate.color = { view ->
            when {
                view.sheet != 3 -> Color.MAGENTA
                view.x == 0.0 && view.y == 0.0 -> blue
                view.x == 1320.0 && view.y == 0.0 -> Color.WHITE
                view.x == 0.0 && view.y == 2840.0 -> Color.GREEN
                view.x == 1320.0 && view.y == 2840.0 -> Color.BLACK
                else -> Color.MAGENTA
            }
        }
        val marker = Color.argb(128, 0, 0, 255)
        val appearance = ThemeSettings(ReadingMode.ADAPTIVE, ImageTreatment.KEEP)
        val session = object : DocumentSession by delegate {
            override fun renderSheet(viewport: SheetViewport, settings: ThemeSettings, signal: CancellationSignal): Bitmap =
                delegate.renderSheet(viewport, settings, signal).also {
                    it.density = 480
                    if (settings == appearance && it.width > 2 && it.height > 1) it.setPixel(2, 1, marker)
                }
        }
        fixture.open(session, fixture.file())
        val output = File(fixture.context.root, "frozen-visible.png")
        fixture.act { reader ->
            reader.setAppearance(appearance)
            reader.updateSheetPosition(SheetPosition(3, 1200.0, 2800.0))
            reader.updateSheetViewport(WorksheetSize(320f, 200f), 1f)
            reader.requestSheetViewport(SheetViewport(3, 1200.0, 2800.0, 1.0, 320, 200), safePaneHeight = 80.0)
            assertTrue(reader.showFrozenPanes)
            assertNotNull(reader.prepareExport(ReaderModel.ExportKind.IMAGE))
            reader.toggleFrozenPanes()
            reader.selectSheet(1)
            reader.setAppearance(ThemeSettings(ReadingMode.ORIGINAL))
            reader.updateSheetViewport(WorksheetSize(80f, 100f), 2f)
            reader.export(Uri.fromFile(output))
        }
        fixture.await { assertNull(it.exportFailure); !it.exporting && it.exportResult?.destination == Uri.fromFile(output) }
        val png = requireNotNull(BitmapFactory.decodeFile(output.path))
        try {
            assertEquals(320, png.width)
            assertEquals(200, png.height)
            val pixels = IntArray(320 * 200)
            png.getPixels(pixels, 0, 320, 0, 0, 320, 200)
            val expected = IntArray(pixels.size) { i ->
                val x = i % 320
                val y = i / 320
                when {
                    (x == 2 || x == 122) && (y == 1 || y == 41) -> marker
                    x < 120 && y < 40 -> blue
                    y < 40 -> Color.WHITE
                    x < 120 -> Color.GREEN
                    else -> Color.BLACK
                }
            }
            assertArrayEquals(expected, pixels)
        } finally { png.recycle() }
    }

    @Test fun cancelledComposedExportRecyclesReturnedPaneAndStopsBeforeNextPane() {
        val session = FakeWorkbook(frozenRows = 2, frozenColumns = 1)
        val signal = CancellationSignal()
        val geometry = session.sheetGeometry(3, signal)
        val plan = requireNotNull(worksheetImageExport(geometry, SheetPosition(3, 1200.0, 2800.0),
            WorksheetSize(2800f, 2800f), 1.0, true, null))
        session.before = { _, _ -> if (session.requests.size == 2) signal.cancel() }
        try {
            plan.render(session, ThemeSettings(ReadingMode.ADAPTIVE), signal).recycle()
            fail("Cancelled pane was published")
        } catch (_: android.os.OperationCanceledException) {
            assertEquals(plan.parts.take(2).map { it.source }, session.requests.toList())
            assertEquals(2, session.images.size)
            assertTrue(session.images.all { it.isRecycled })
        }
    }

    @Test fun imageExportCapturesTheCurrentSheetPoseBeforeDestinationSelection() = fixture().use { fixture ->
        val session = FakeWorkbook()
        fixture.open(session, fixture.file())
        val request = worksheetRequest(SheetPosition(3), 320.0, 240.0, 1.5)
        fixture.act {
            it.requestSheetViewport(request)
            assertNull("An unknown visible extent must not export padded render bounds", it.prepareExport(ReaderModel.ExportKind.IMAGE))
            it.updateSheetViewport(WorksheetSize(320f, 240f), 1.5f)
        }
        fixture.await { covers(it.sheetFrame, request) && !it.sheetsLoading }
        val pose = SheetPosition(3, 500.125, 1000.25, 1.75f)
        val destination = File(fixture.context.root, "visible-sheet.png")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        session.before = { viewport, signal ->
            if (viewport.x == pose.x && viewport.y == pose.y) { entered.countDown(); awaitRelease(release, signal) }
        }
        try {
            fixture.act {
                assertEquals(0, it.info!!.pageCount)
                it.updateSheetPosition(pose)
                it.updateSheetViewport(WorksheetSize(3840f, 2160f), 1.375f) // Rotation/resize precedes a fresh raster.
                assertTrue(covers(it.sheetFrame, request))
                assertTrue(requireNotNull(it.prepareExport(ReaderModel.ExportKind.IMAGE)).endsWith("-sheet-4.png"))
                it.updateSheetViewport(WorksheetSize(480f, 640f), 2f) // Destination picker cannot change the snapshot.
                it.selectSheet(1) // Destination selection can finish after the reader navigated elsewhere.
                it.export(Uri.fromFile(destination))
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val pausedBeforeCompletion = session.pauses.get()
            fixture.act { it.setAppVisible(false) }
            release.countDown()
            fixture.await { !it.exporting && it.notice == "Export saved." && session.pauses.get() > pausedBeforeCompletion }
            assertFalse("Export must release its restarted worker off the UI thread", session.pausedOnMain.get())
            val exported = session.requests.last()
            assertEquals(pose.sheet, exported.sheet)
            assertEquals(pose.x, exported.x, 0.0)
            assertEquals(pose.y, exported.y, 0.0)
            assertEquals(2800, exported.width); assertEquals(1575, exported.height)
            val visibleScale = pose.zoom * 1.375
            assertEquals(3840 / visibleScale, exported.width / exported.scale, .000001)
            assertEquals(2160 / visibleScale, exported.height / exported.scale, .000001)
            val bitmap = requireNotNull(BitmapFactory.decodeFile(destination.path))
            try {
                assertEquals(2800, bitmap.width); assertEquals(1575, bitmap.height)
                assertEquals(Color.MAGENTA, bitmap.getPixel(bitmap.width / 2, bitmap.height / 2))
            } finally { bitmap.recycle() }
        } finally { release.countDown() }
    }

    @Test fun liveWorksheetMotionInvalidatesReaderOnlyAtSettlement() = fixture().use { fixture ->
        val session = FakeWorkbook()
        fixture.open(session, fixture.file())
        val latest = SheetPosition(3, 735.25, 1640.5, 1.5f)
        fixture.act { model ->
            val initialRevision = model.changes.value
            repeat(120) { index ->
                model.updateSheetPosition(latest.copy(x = latest.x * (index + 1) / 120.0,
                    y = latest.y * (index + 1) / 120.0))
            }
            assertEquals("Export and persistence read the live native pose", latest, model.sheetPosition)
            assertEquals("Motion does not invalidate the reader", initialRevision, model.changes.value)
            model.flushDocumentState()
            val settledRevision = model.changes.value
            assertTrue("Settlement publishes the final pose", settledRevision > initialRevision)
            model.flushDocumentState()
            assertEquals("An unchanged flush does not rebuild the reader", settledRevision, model.changes.value)
            model.selectSheet(1)
            assertTrue("External sheet navigation remains observable", model.changes.value > settledRevision)
            assertEquals(1, model.sheetPosition.sheet)
        }
    }

    /** One ordinary opt-in fair turn: real XLSX decoder, model supply and current-owner pixels. */
    @Test(timeout = 55_000)
    fun stagedXlsxPanZoomKeepsNativePixelsAndRejectsStaleOwner() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.STAGED_SHEET_MODEL_CACHE)
        check(Looper.myLooper() != Looper.getMainLooper())
        val started = SystemClock.uptimeMillis()
        val deadline = started + 20_000L
        val finalDeadline = started + 50_000L
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val token = args.getString("sheetRenderToken")
        assumeTrue("No staged worksheet model-cache qualification requested", token != null)
        require(requireNotNull(token).matches(Regex("[a-f0-9]{32}")))
        val requestHash = requireNotNull(args.getString("sheetRenderRequestSha256"))
        require(requestHash.matches(Regex("[a-f0-9]{64}")))
        val directory = File(instrumentation.targetContext.cacheDir.canonicalFile, "sheet-render/$token")
        require(directory.isDirectory && directory.canonicalFile == directory)
        val input = File(directory, "input.bin")
        val requestFile = File(directory, "request.json")
        require(input.canonicalFile == input && requestFile.canonicalFile == requestFile)
        require(requestFile.isFile && requestFile.length() in 1..8192)
        val requestBytes = requestFile.inputStream().use { source ->
            val bytes = ByteArray(8193); var count = 0
            while (count < bytes.size) {
                checkRealSheetDeadline(deadline)
                val read = source.read(bytes, count, bytes.size - count)
                if (read < 0) break
                count += read
            }
            require(count in 1..8192)
            bytes.copyOf(count)
        }
        assertEquals(requestHash, MessageDigest.getInstance("SHA-256").digest(requestBytes).toHexString())
        val request = JSONObject(String(requestBytes, Charsets.UTF_8))
        require(request.getInt("schema") == 1)
        val sourceHash = request.getString("inputSha256")
        val appHash = request.getString("appSha256")
        require(sourceHash.matches(Regex("[a-f0-9]{64}")) && appHash.matches(Regex("[a-f0-9]{64}")))
        val name = request.getString("displayName")
        require(name.length in 1..256 && '/' !in name && '\\' !in name && name.endsWith(".xlsx", ignoreCase = true))
        val output = File(directory, "model-cache-pan-zoom.json")
        val temporary = File(directory, "model-cache-pan-zoom.json.part")
        require(!output.exists() && !temporary.exists())
        val sessions = CopyOnWriteArrayList<RealNativeWorksheet>()
        val checkpoints = JSONArray()
        val appearance = ThemeSettings(mode = ReadingMode.ORIGINAL)
        val report = JSONObject().put("schema", 1).put("token", token).put("requestSha256", requestHash)
            .put("inputSha256", sourceHash).put("mode", "ORIGINAL").put("checkpoints", checkpoints)
            .put("activeBudgetMs", 20_000).put("reportDeadlineMs", 50_000).put("junitTimeoutMs", 55_000)
            .put("qualification", "Real post-decode pixel hashes, cache calls and model owner/coverage; no gesture or presentation speed claim")
        var failure: Throwable? = null
        try {
            assertEquals(sourceHash, hashRealSheetFile(input, 16L * 1024 * 1024, deadline))
            val actualApp = hashRealSheetFile(File(instrumentation.targetContext.applicationInfo.sourceDir), 268435456L, deadline)
            report.put("appSha256", actualApp).put("testApkSha256",
                hashRealSheetFile(File(instrumentation.context.applicationInfo.sourceDir), 268435456L, deadline))
            assertEquals(appHash, actualApp)
            fixture().use { fixture ->
                fun awaitModel(predicate: (ReaderModel) -> Boolean) {
                    while (true) {
                        checkRealSheetDeadline(deadline)
                        var done = false
                        fixture.act { reader ->
                            assertNull(reader.error); assertNull(reader.sheetsError)
                            done = predicate(reader)
                        }
                        if (done) return
                        Thread.sleep(10)
                    }
                }
                fun awaitLatch(latch: CountDownLatch) {
                    do {
                        checkRealSheetDeadline(deadline)
                        fixture.act { assertNull(it.error); assertNull(it.sheetsError) }
                    } while (!latch.await(10, TimeUnit.MILLISECONDS))
                }
                val uri = Uri.fromFile(input)
                val opener: suspend (CopySettings?, CancellationSignal) -> PreparedDocument = { _, signal ->
                    // Own the result across cancellable IO-to-Main delivery, as production prepareSource does.
                    var pending: PreparedDocument? = null
                    try {
                        withContext(Dispatchers.IO) {
                            checkRealSheetDeadline(deadline)
                            val engine = DocumentEngine.open(fixture.context,
                                ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY), name,
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", signal)
                            try {
                                check(engine.info.supportsSheets && engine.info.pageCount == 0 && engine.info.fidelity == "VISUAL_BEST_EFFORT")
                                check(engine.info.warnings.none { it.startsWith("Original-layout view unavailable:") })
                                checkRealSheetDeadline(deadline)
                                val session = RealNativeWorksheet(engine, deadline)
                                sessions += session
                                pending = PreparedDocument(sourceHash, input.length(), name, engine.info.mimeType, session, uri, null)
                            } catch (error: Throwable) { engine.close(); throw error }
                        }
                        requireNotNull(pending).also { pending = null }
                    } finally {
                        pending?.let { orphan -> withContext(NonCancellable + Dispatchers.IO) { orphan.close() } }
                    }
                }
                fun checkpoint(label: String, session: RealNativeWorksheet, expected: Int) {
                    assertEquals(label, expected, session.calls.size)
                    assertEquals("$label completed pixel decodes", expected, session.pixelDecodes.get())
                    assertEquals("$label complete decoder observations", expected, session.decoded.size)
                    assertTrue(session.calls.all { it.second == appearance })
                    checkpoints.put(JSONObject().put("phase", label).put("nativeCalls", session.calls.size)
                        .put("pixelDecodes", session.pixelDecodes.get()))
                }
                fun assertPixels(reader: ReaderModel, owner: Long, viewport: SheetViewport,
                    decoded: RealSheetDecode, original: SheetFrame? = null) {
                    assertEquals(owner, reader.documentId)
                    assertEquals(sourceHash, reader.documentHash)
                    assertEquals(viewport.sheet, reader.sheetPosition.sheet)
                    assertEquals(viewport.sheet, requireNotNull(reader.sheetGeometry).sheet.index)
                    assertTrue("Current owner must cover the requested scale/range", covers(reader.sheetFrame, viewport))
                    val frame = requireNotNull(reader.sheetFrame)
                    assertEquals(decoded.tiles.size, frame.regions.size)
                    frame.regions.forEach { raster ->
                        assertEquals(viewport.sheet, raster.viewport.sheet)
                        assertEquals(viewport.scale, raster.viewport.scale, 0.0)
                        assertFalse(raster.bitmap.isRecycled)
                        assertEquals("Accepted tile must equal the actual native decoded pixels", decoded.tiles.getValue(raster.viewport),
                            hashRealSheetPixels(raster.bitmap, Rect(0, 0, raster.bitmap.width, raster.bitmap.height), deadline))
                        original?.let { assertSame(it.regions.single { region -> region.viewport == raster.viewport }.bitmap, raster.bitmap) }
                    }
                    assertEquals(0, requireNotNull(reader.info).pageCount)
                }
                try {
                    fixture.act { it.openPreparedDocument(uri, opener) }
                    awaitModel { !it.loading && it.sheetMode && it.sheetGeometry != null }
                    val first = sessions.single()
                    lateinit var a: SheetViewport
                    var owner = 0L
                    var revision = 0L
                    fixture.act { reader ->
                        val sheet = requireNotNull(reader.sheetGeometry).sheet
                        require(sheet.width >= 1024.0 && sheet.height >= 512.0) { "Fixture must expose two full worksheet tiles" }
                        a = SheetViewport(sheet.index, 0.0, 0.0, 1.0, 1024, 512)
                        owner = reader.documentId; revision = reader.sheetSelectionRevision
                        assertEquals(first.documentFontGeneration, reader.documentFontGeneration)
                        reader.setAppearance(appearance)
                        reader.requestSheetViewport(a)
                    }
                    awaitModel { covers(it.sheetFrame, a) && !it.sheetWorkerRunning() }
                    val nativeA = first.decoded.single()
                    assertTrue("The staged origin must contain visible source ink, not an all-paper raster", nativeA.darkPixels > 100)
                    lateinit var originalA: SheetFrame
                    fixture.act { reader ->
                        originalA = requireNotNull(reader.sheetFrame)
                        assertEquals(2, originalA.regions.size)
                        assertPixels(reader, owner, a, nativeA)
                        // This smaller pan spans the same two native tiles; no decode is needed.
                        val pan = a.copy(x = 256.0, width = 512)
                        reader.requestSheetViewport(pan)
                        assertPixels(reader, owner, pan, nativeA, originalA)
                        reader.requestSheetViewport(a)
                        assertPixels(reader, owner, a, nativeA, originalA)
                        assertFalse(reader.sheetsLoading)
                    }
                    checkpoint("initial-and-cached-pan", first, 1)

                    val b = a.copy(scale = 2.0)
                    val zoom = RealSheetGate(b)
                    first.gate = zoom
                    fixture.act { it.requestSheetViewport(b) }
                    awaitLatch(zoom.ready)
                    fixture.act { reader ->
                        assertSame(originalA, reader.sheetFrame)
                        assertPixels(reader, owner, a, nativeA, originalA)
                        assertFalse("Retained A is not current-scale B coverage", covers(reader.sheetFrame, b))
                        reader.setAppVisible(false)
                        assertPixels(reader, owner, a, nativeA, originalA)
                    }
                    awaitLatch(zoom.finished); awaitLatch(first.paused)
                    assertTrue(requireNotNull(zoom.image).isRecycled)
                    assertEquals(0, first.active.get())
                    fixture.act { reader -> reader.requestSheetViewport(a); reader.setAppVisible(true) }
                    awaitModel { covers(it.sheetFrame, a) && !it.sheetWorkerRunning() }
                    fixture.act { reader -> repeat(3) {
                        reader.requestSheetViewport(a)
                        assertPixels(reader, owner, a, nativeA, originalA)
                        assertFalse(reader.sheetsLoading)
                    } }
                    checkpoint("interrupted-zoom-return-A", first, 2)

                    fixture.act { it.requestSheetViewport(b) }
                    awaitModel { covers(it.sheetFrame, b) && !it.sheetWorkerRunning() }
                    val nativeB = first.decoded.last()
                    assertTrue("The current zoom must contain visible source ink", nativeB.darkPixels > 100)
                    fixture.act { reader ->
                        assertEquals(b, nativeB.viewport)
                        assertPixels(reader, owner, b, nativeB)
                        reader.requestSheetViewport(a)
                        assertPixels(reader, owner, a, nativeA, originalA)
                        assertEquals(revision, reader.sheetSelectionRevision)
                        assertEquals(first.documentFontGeneration, reader.documentFontGeneration)
                    }
                    checkpoint("completed-zoom-return-A", first, 3)

                    val stale = RealSheetGate(a.copy(scale = 3.0))
                    first.gate = stale
                    fixture.act { it.requestSheetViewport(stale.viewport) }
                    awaitLatch(stale.ready)
                    fixture.act { reader ->
                        assertPixels(reader, owner, a, nativeA, originalA)
                        reader.openPreparedDocument(uri, opener)
                        assertNotEquals(owner, reader.documentId)
                        assertNull("New document owner explicitly clears old frame", reader.sheetFrame)
                        assertNull(reader.requestSheetViewport(a, owner, revision))
                    }
                    awaitLatch(stale.finished); awaitLatch(first.closed)
                    assertTrue(requireNotNull(stale.image).isRecycled)
                    awaitModel { !it.loading && it.sheetGeometry != null && sessions.size == 2 }
                    checkpoint("retired-owner-late-raster", first, 4)
                    val current = sessions.last()
                    var currentOwner = 0L
                    fixture.act { reader ->
                        currentOwner = reader.documentId
                        assertNull(reader.sheetFrame)
                        assertEquals(a.sheet, requireNotNull(reader.sheetGeometry).sheet.index)
                        assertEquals(current.documentFontGeneration, reader.documentFontGeneration)
                        reader.setAppearance(appearance)
                        assertNull(reader.requestSheetViewport(a, owner, revision))
                        reader.requestSheetViewport(a)
                    }
                    awaitModel { covers(it.sheetFrame, a) && !it.sheetWorkerRunning() }
                    fixture.act { reader ->
                        assertPixels(reader, currentOwner, a, current.decoded.single())
                        assertEquals(current.documentFontGeneration, reader.documentFontGeneration)
                        assertEquals("Same source/original appearance must decode the same tile pixels", nativeA.tiles, current.decoded.single().tiles)
                        val frame = requireNotNull(reader.sheetFrame)
                        frame.regions.forEach { raster -> assertNotSame(originalA.regions.single { it.viewport == raster.viewport }.bitmap, raster.bitmap) }
                        assertNull(reader.requestSheetViewport(stale.viewport, owner, revision))
                        assertSame(frame, reader.sheetFrame)
                        originalA.regions.forEach { raster ->
                            assertFalse(raster.bitmap.isRecycled)
                            assertEquals(nativeA.tiles.getValue(raster.viewport), hashRealSheetPixels(raster.bitmap,
                                Rect(0, 0, raster.bitmap.width, raster.bitmap.height), deadline))
                        }
                    }
                    checkpoint("current-owner-fresh-A", current, 1)
                    assertEquals(listOf(a, b, b, stale.viewport), first.calls.map { it.first })
                    assertEquals(listOf(a), current.calls.map { it.first })
                    report.put("oldDocumentId", owner).put("currentDocumentId", currentOwner)
                        .put("pixelCoverageAndOwnerAssertionsComplete", true)
                } finally { sessions.forEach { it.gate?.release?.countDown() } }
            }
            assertEquals(2, sessions.size)
            assertTrue("Both real owned sessions must finish close", sessions.all { it.closed.count == 0L })
            report.put("ownedSessionsClosed", true)
        } catch (error: Throwable) { failure = error }
        finally {
            report.put("sessions", JSONArray(sessions.map { session ->
                JSONObject().put("nativeCalls", JSONArray(session.calls.map { (viewport, _) -> realSheetViewportJson(viewport) }))
                    .put("nativeCallCount", session.calls.size).put("pixelDecodeCallbacks", session.pixelDecodes.get())
                    .put("decodes", JSONArray(session.decoded.map { decoded ->
                        realSheetViewportJson(decoded.viewport).put("darkPixels", decoded.darkPixels).put("tiles", JSONArray(decoded.tiles.map { (viewport, hash) ->
                            realSheetViewportJson(viewport).put("argbSha256", hash)
                        }))
                    })).put("closed", session.closed.count == 0L)
            }))
            try {
                val finalInput = hashRealSheetFile(input, 16L * 1024 * 1024, finalDeadline)
                val finalRequest = hashRealSheetFile(requestFile, 8192L, finalDeadline)
                report.put("finalInputSha256", finalInput).put("finalRequestSha256", finalRequest)
                assertEquals(sourceHash, finalInput); assertEquals(requestHash, finalRequest)
                checkRealSheetDeadline(finalDeadline)
            } catch (error: Throwable) { if (failure == null) failure = error else failure!!.addSuppressed(error) }
            report.put("status", when (failure) {
                null -> "passed"
                is java.util.concurrent.TimeoutException, is InterruptedException, is kotlinx.coroutines.CancellationException -> "inconclusive"
                else -> "failed"
            }).put("elapsedMs", SystemClock.uptimeMillis() - started)
            failure?.let { report.put("errorClass", it.javaClass.name).put("error", it.message.orEmpty().take(2048)) }
            val bytes = report.toString(2).toByteArray(Charsets.UTF_8)
            require(bytes.size <= 65536)
            temporary.writeBytes(bytes)
            check(temporary.renameTo(output))
        }
        failure?.let { throw it }
    }

    private class RealSheetGate(val viewport: SheetViewport) {
        val ready = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val release = CountDownLatch(1)
        @Volatile var image: Bitmap? = null
    }
    private data class RealSheetDecode(val viewport: SheetViewport, val tiles: Map<SheetViewport, String>, val darkPixels: Int)

    /** Count completed native pixel decodes through the real post-decode original callback. */
    private inner class RealNativeWorksheet(private val delegate: DocumentSession, private val deadline: Long) :
        DocumentSession by delegate, DocumentFontRefreshableSession by (delegate as DocumentFontRefreshableSession),
        NativeSheetRasterSource, NativeSheetRaster {
        private val native = requireNotNull(delegate.nativeSheetRaster)
        override val nativeSheetRaster: NativeSheetRaster get() = this
        val calls = CopyOnWriteArrayList<Pair<SheetViewport, ThemeSettings>>()
        val decoded = CopyOnWriteArrayList<RealSheetDecode>()
        val pixelDecodes = AtomicInteger()
        val active = AtomicInteger()
        val paused = CountDownLatch(1)
        val closed = CountDownLatch(1)
        @Volatile var gate: RealSheetGate? = null
        override fun renderSheet(viewport: SheetViewport, settings: ThemeSettings, signal: CancellationSignal): Bitmap =
            error("Qualification must use the real native raster capability")
        override fun renderSheetWithOriginal(viewport: SheetViewport, settings: ThemeSettings, signal: CancellationSignal,
            admitted: List<Rect>?, onOriginal: ((Bitmap, List<RasterRegion>?) -> Unit)?, admission: SheetRenderAdmission<*>?): Bitmap {
            signal.throwIfCanceled(); checkRealSheetDeadline(deadline)
            require(admission?.isRequired == true && settings.mode == ReadingMode.ORIGINAL) {
                "Only explicit ORIGINAL demand is qualified"
            }
            val areas = requireNotNull(admitted)
            val held = gate
            require(held == null || held.viewport == viewport) { "Unexpected patch while waiting for the exact zoom gate" }
            calls += viewport to settings
            active.incrementAndGet()
            var image: Bitmap? = null
            try {
                image = native.renderSheetWithOriginal(viewport, settings, signal, admitted, { bitmap, regions ->
                    pixelDecodes.incrementAndGet()
                    var darkPixels = 0
                    val tiles = areas.associate { area ->
                        SheetViewport(viewport.sheet, viewport.x + area.left / viewport.scale,
                            viewport.y + area.top / viewport.scale, viewport.scale, area.width(), area.height()) to
                            hashRealSheetPixels(bitmap, area, deadline) { darkPixels += it }
                    }
                    decoded += RealSheetDecode(viewport, tiles, darkPixels)
                    onOriginal?.invoke(bitmap, regions)
                }, admission)
                if (held != null) {
                    held.image = image; held.ready.countDown()
                    while (!held.release.await(10, TimeUnit.MILLISECONDS)) {
                        signal.throwIfCanceled(); checkRealSheetDeadline(deadline)
                    }
                    signal.throwIfCanceled(); checkRealSheetDeadline(deadline)
                }
                return requireNotNull(image).also { image = null }
            } finally {
                image?.recycle()
                if (gate === held) gate = null
                active.decrementAndGet()
                held?.finished?.countDown()
            }
        }
        override fun pauseSheets() {
            check(Looper.myLooper() != Looper.getMainLooper())
            delegate.pauseSheets(); paused.countDown()
        }
        override fun close() { delegate.close(); closed.countDown() }
    }

    private fun checkRealSheetDeadline(deadline: Long) {
        if (Thread.currentThread().isInterrupted || SystemClock.uptimeMillis() >= deadline)
            throw java.util.concurrent.TimeoutException("Real worksheet qualification exceeded its bounded fair turn")
    }
    private fun hashRealSheetPixels(bitmap: Bitmap, area: Rect, deadline: Long, onDarkPixels: ((Int) -> Unit)? = null): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val row = IntArray(area.width())
        val bytes = ByteArray(row.size * 4)
        var darkPixels = 0
        for (y in area.top until area.bottom) {
            checkRealSheetDeadline(deadline)
            bitmap.getPixels(row, 0, row.size, area.left, y, row.size, 1)
            row.forEachIndexed { x, pixel ->
                if (onDarkPixels != null && pixel ushr 24 == 255 && Color.red(pixel) < 160 &&
                    Color.green(pixel) < 160 && Color.blue(pixel) < 160) darkPixels++
                bytes[x * 4] = (pixel ushr 24).toByte(); bytes[x * 4 + 1] = (pixel ushr 16).toByte()
                bytes[x * 4 + 2] = (pixel ushr 8).toByte(); bytes[x * 4 + 3] = pixel.toByte()
            }
            digest.update(bytes)
        }
        onDarkPixels?.invoke(darkPixels)
        return digest.digest().toHexString()
    }
    private fun hashRealSheetFile(file: File, limit: Long, deadline: Long): String {
        require(file.isFile && file.length() in 1..limit)
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(65536); var total = 0L
            while (true) {
                checkRealSheetDeadline(deadline)
                val count = input.read(buffer)
                if (count < 0) break
                total += count; require(total <= limit); digest.update(buffer, 0, count)
            }
        }
        return digest.digest().toHexString()
    }
    private fun realSheetViewportJson(viewport: SheetViewport) = JSONObject()
        .put("sheet", viewport.sheet).put("x", viewport.x).put("y", viewport.y).put("scale", viewport.scale)
        .put("width", viewport.width).put("height", viewport.height)


    private fun ReaderModel.installCoverConverter(
        converter: (Bitmap, List<RasterRegion>?, CancellationSignal) -> DocumentPreviews.Companion.Cached
    ) = ReaderModel::class.java.getDeclaredField("sheetCoverCapture").apply { isAccessible = true }.set(this, converter)

    private fun ReaderModel.installCoverPreparation(
        prepare: (DocumentPreviews, String, DocumentPreviews.Companion.Cached, PreviewFontDependency?) -> DocumentPreviews.PreparedPage?
    ) = ReaderModel::class.java.getDeclaredField("sheetCoverPrepare").apply { isAccessible = true }.set(this, prepare)

    private fun ReaderModel.coverWasSaved(): Boolean =
        ReaderModel::class.java.getDeclaredField("previewSaved").apply { isAccessible = true }.getBoolean(this)

    private fun ReaderPersistenceTest.Fixture.coverFile(file: File, session: DocumentSession): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString()
        return File(File(context.cacheDir, DocumentPreviews.RECENT_CACHE_DIRECTORY),
            "${DocumentPreviews.key(hash, session.info.mimeType)}.png")
    }

    private fun ReaderPersistenceTest.Fixture.drainCoverWrites() {
        val completed = CountDownLatch(1)
        DocumentPreviews({ File(context.cacheDir, "worksheet-preview-barrier") }) { _, image, _ ->
            image.recycle(); completed.countDown()
        }.use { barrier ->
            barrier.saveText(DocumentPreviews.key("a".repeat(64), "text/plain"), "Worksheet preview barrier", fontDependency = PreviewFontDependency.NONE)
            assertTrue("Preview writer drained", completed.await(5, TimeUnit.SECONDS))
        }
    }

    /** Exercises unchanged ownership, in-place reuse, and a separate transient callback bitmap. */
    private class CoverLifetimeWorkbook(private val callbackOnly: Boolean = false, private val separateBorrow: Boolean = false,
        private val delegate: FakeWorkbook = FakeWorkbook()) :
        DocumentSession by delegate, NativeSheetRasterSource, NativeSheetRaster {
        override val nativeSheetRaster: NativeSheetRaster get() = this
        val renders = AtomicInteger()
        val genericCalls = AtomicInteger()
        val callbackReturned = AtomicBoolean()
        val closed = AtomicBoolean()
        override fun close() { closed.set(true); delegate.close() }
        val originalRegions = listOf(RasterRegion(.25f, .25f, .75f, .75f))
        @Volatile var image: Bitmap? = null
        override fun renderSheet(viewport: SheetViewport, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
            genericCalls.incrementAndGet()
            return delegate.renderSheet(viewport, settings, signal)
        }
        override fun renderSheetWithOriginal(viewport: SheetViewport, settings: ThemeSettings, signal: CancellationSignal,
            admitted: List<Rect>?, onOriginal: ((Bitmap, List<RasterRegion>?) -> Unit)?, admission: SheetRenderAdmission<*>?): Bitmap =
            renderSheetWithOriginalLifetime(viewport, settings, signal, admitted,
                onOriginal?.let { capture -> { bitmap, regions, _ -> capture(bitmap, regions) } }, admission)

        override fun renderSheetWithOriginalLifetime(viewport: SheetViewport, settings: ThemeSettings, signal: CancellationSignal,
            admitted: List<Rect>?, onOriginal: ((Bitmap, List<RasterRegion>?, SheetOriginalLifetime) -> Unit)?,
            admission: SheetRenderAdmission<*>?): Bitmap {
            signal.throwIfCanceled()
            assertEquals(ReadingMode.ORIGINAL, settings.mode)
            renders.incrementAndGet()
            val original = Bitmap.createBitmap(viewport.width, viewport.height, Bitmap.Config.ARGB_8888)
            image = original
            try {
                original.eraseColor(Color.CYAN)
                Canvas(original).drawRect(viewport.width / 2f, 0f, viewport.width.toFloat(), viewport.height.toFloat(),
                    android.graphics.Paint().apply { color = Color.RED })
                admission?.afterDecode(original, Bitmap::recycle)
                val borrowedRegions = originalRegions.toMutableList()
                onOriginal?.invoke(original, borrowedRegions, if (callbackOnly) SheetOriginalLifetime.CALLBACK_ONLY
                    else SheetOriginalLifetime.RETURNED_UNCHANGED)
                callbackReturned.set(true)
                borrowedRegions.clear() // Metadata's borrow ends even when returned pixels are owned.
                signal.throwIfCanceled()
                if (separateBorrow) {
                    check(callbackOnly)
                    val result = Bitmap.createBitmap(viewport.width, viewport.height, Bitmap.Config.ARGB_8888)
                    try { result.eraseColor(Color.GREEN) }
                    catch (failure: Throwable) { result.recycle(); throw failure }
                    original.recycle()
                    return result
                }
                if (callbackOnly) original.eraseColor(Color.GREEN)
                return original
            } catch (failure: Throwable) {
                if (!original.isRecycled) original.recycle()
                throw failure
            }
        }
    }

    private class NativeWorkbook(val delegate: FakeWorkbook = FakeWorkbook(), private val available: Boolean = true,
        private val inlineOriginal: Boolean = true) :
        DocumentSession by delegate, NativeSheetRasterSource, NativeSheetRaster {
        override val nativeSheetRaster: NativeSheetRaster? get() = if (available) this else null
        override fun supportsOriginalSheetCapture(settings: ThemeSettings) = inlineOriginal || settings.mode == ReadingMode.ORIGINAL
        data class Call(val viewport: SheetViewport, val signal: CancellationSignal, val admitted: List<Rect>?,
            val admission: SheetRenderAdmission<*>?, val hasOriginalCallback: Boolean, val original: Bitmap)
        val calls = CopyOnWriteArrayList<Call>()
        val genericCalls = AtomicInteger()
        val originalCallbacks = AtomicInteger()
        val themed = AtomicInteger()
        val regions = listOf(RasterRegion(.25f, .25f, .75f, .75f))
        @Volatile var before: (SheetViewport, CancellationSignal) -> Unit = { _, _ -> }
        override fun renderSheet(viewport: SheetViewport, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
            genericCalls.incrementAndGet()
            return delegate.renderSheet(viewport, settings, signal)
        }
        override fun renderSheetWithOriginal(viewport: SheetViewport, settings: ThemeSettings, signal: CancellationSignal,
            admitted: List<Rect>?, onOriginal: ((Bitmap, List<RasterRegion>?) -> Unit)?, admission: SheetRenderAdmission<*>?): Bitmap {
            signal.throwIfCanceled()
            val original = Bitmap.createBitmap(viewport.width, viewport.height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.CYAN) }
            calls += Call(viewport, signal, admitted, admission, onOriginal != null, original)
            try {
                before(viewport, signal)
                signal.throwIfCanceled()
                if (admission?.isScaleObsolete() == true) throw SheetRenderSuperseded()
                admission?.afterDecode(original, Bitmap::recycle)
                onOriginal?.let { originalCallbacks.incrementAndGet(); it(original, regions) }
                assertEquals(ReadingMode.ADAPTIVE, settings.mode)
                original.eraseColor(Color.GREEN)
                themed.incrementAndGet()
                return original
            } catch (failure: Throwable) {
                if (!original.isRecycled) original.recycle()
                throw failure
            }
        }
    }

    private class FakeWorkbook(frozenRows: Int = 0, frozenColumns: Int = 0, showHeadings: Boolean = true) : DocumentSession {
        override val info = DocumentInfo("Workbook", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "xlsx", 0, true, "STRUCTURED", supportsSheets = true)
        private val sheets = listOf(1, 3).map { index ->
            SheetInfo(index, "Sheet $index", 1_048_576, 16_384, 10, 4, 1_966_080.0, 29_360_128.0,
                showHeadings = showHeadings, freezeRows = frozenRows, freezeColumns = frozenColumns)
        }
        private val geometry = sheets.associate { it.index to SheetGeometry(it) }
        val requests = CopyOnWriteArrayList<SheetViewport>()
        val textRequests = CopyOnWriteArrayList<SheetCellRange>()
        val images = CopyOnWriteArrayList<Bitmap>()
        val workbookCalls = AtomicInteger()
        val printInfoCalls = AtomicInteger()
        val maximumActive = AtomicInteger()
        val pauses = AtomicInteger()
        val pausedOnMain = AtomicBoolean()
        private val active = AtomicInteger()
        @Volatile var color: (SheetViewport) -> Int = { Color.MAGENTA }
        @Volatile var before: (SheetViewport, CancellationSignal) -> Unit = { _, _ -> }
        @Volatile var beforeText: (SheetCellRange, CancellationSignal) -> Unit = { _, _ -> }
        override fun workbook(signal: CancellationSignal): WorkbookInfo {
            signal.throwIfCanceled(); workbookCalls.incrementAndGet(); return WorkbookInfo(sheets, 3)
        }
        override fun printInfo(signal: CancellationSignal): DocumentInfo {
            signal.throwIfCanceled(); printInfoCalls.incrementAndGet(); return info.copy(pageCount = 2)
        }
        override fun sheetGeometry(index: Int, signal: CancellationSignal): SheetGeometry {
            signal.throwIfCanceled(); return requireNotNull(geometry[index])
        }
        override fun renderSheet(viewport: SheetViewport, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
            signal.throwIfCanceled()
            // Idle cover work has its own tests; it deliberately renders in original colors.
            if (settings.mode == ReadingMode.ORIGINAL) return Bitmap.createBitmap(viewport.width, viewport.height, Bitmap.Config.ARGB_8888)
                .also { it.eraseColor(Color.MAGENTA) }
            val count = active.incrementAndGet()
            maximumActive.updateAndGet { maxOf(it, count) }
            requests += viewport
            try {
                before(viewport, signal)
                return Bitmap.createBitmap(viewport.width, viewport.height, Bitmap.Config.ARGB_8888).also {
                    it.eraseColor(color(viewport)); images += it
                }
            } finally { active.decrementAndGet() }
        }
        override fun sheetText(range: SheetCellRange, signal: CancellationSignal): String {
            signal.throwIfCanceled()
            textRequests += range
            beforeText(range, signal)
            return "Sheet ${range.sheet} text"
        }
        override fun pauseSheets() { pausedOnMain.set(Looper.myLooper() == Looper.getMainLooper()); pauses.incrementAndGet() }
        override fun text(signal: CancellationSignal) = "Cell values"
        override fun json(signal: CancellationSignal) = "{}"
        override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap =
            error("Normal worksheet reading must not paginate")
        override fun close() = Unit
    }

    private fun awaitRelease(release: CountDownLatch, signal: CancellationSignal) {
        while (!release.await(10, TimeUnit.MILLISECONDS)) signal.throwIfCanceled()
    }
}
