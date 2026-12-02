package app.smallthingz.alldoc.engine

import app.smallthingz.alldoc.ui.MarkdownRangePoint
import app.smallthingz.alldoc.ui.MarkdownRangeLabels
import app.smallthingz.alldoc.ui.renderedMarkdownCopy
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.graphics.PointF
import app.smallthingz.alldoc.ui.nativePageAllSelection
import app.smallthingz.alldoc.ui.nativePageRangeSelection
import app.smallthingz.alldoc.ui.nativePageWordSelection
import android.os.CancellationSignal
import android.os.OperationCanceledException
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.caverock.androidsvg.SVG
import app.smallthingz.alldoc.fonts.DocumentFontSnapshot
import app.smallthingz.alldoc.fonts.FontFaceMetadata
import app.smallthingz.alldoc.fonts.ManagedFontFace
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONArray
import org.json.JSONObject
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DiagramRegionTest {
    @Test fun markdownCoverDependenciesFollowParsedFontUsingFences() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val signal = CancellationSignal()
        val plain = app.smallthingz.alldoc.core.MarkdownDocument.parse("Ordinary prose and `code`.")
        val math = app.smallthingz.alldoc.core.MarkdownDocument.parse("```math\n\\frac{1}{2}\n```")
        val mixed = app.smallthingz.alldoc.core.MarkdownDocument.parse("```math\nx\n```\n\n```mermaid\ngraph TD; A --> B\n```")
        capturedPlan {}.use { prepared ->
            for (document in listOf(plain, math, mixed)) for (plan in listOf(null, prepared)) {
                MarkdownSession("owned.md", "text/markdown", document.toDocument(), signal, context,
                    preparedDiagramFonts = plan).use { session ->
                    val expected = if (document !== mixed) app.smallthingz.alldoc.ui.PreviewFontDependency.NONE
                        else plan?.fingerprint?.let { app.smallthingz.alldoc.ui.PreviewFontDependency(it) }
                    assertEquals(expected, app.smallthingz.alldoc.ui.PreviewFontDependency.from(session))
                }
            }
        }
    }

    private data class Fixture(val svg: String, val width: Float = 400f, val height: Float = 200f) {
        val graphic = DiagramGraphic(svg, width, height)
    }
    private fun fixture(viewBox: String = "0 0 400 200", body: String = """
        <rect x="0" y="0" width="200" height="200" fill="#ff0000"/>
        <rect x="200" y="0" width="200" height="200" fill="#0000ff"/>
        <rect x="92" y="45" width="216" height="10" fill="#00ff00"/>
        <path d="M20 160 H380" stroke="#000000" stroke-width="2"/>
    """) = Fixture("""<svg xmlns="http://www.w3.org/2000/svg" width="400" height="200" viewBox="$viewBox">$body</svg>""")
    private fun pixels(bitmap: Bitmap) = IntArray(bitmap.width * bitmap.height).also {
        bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    }

    /** Independent oracle: resolve SVG once into a vector Picture at the base plane, then replay it.
     * No enlarged whole-page bitmap and no raster(newWidth) layout are used for detail expectations. */
    private fun expectedFromBase(fixture: Fixture, baseWidth: Int, baseHeight: Int, region: PageRegion): Bitmap {
        val document = SVG.getFromString(fixture.svg)
        document.setDocumentWidth(baseWidth.toFloat())
        document.setDocumentHeight(baseHeight.toFloat())
        val picture = document.renderToPicture(baseWidth, baseHeight)
        val expected = Bitmap.createBitmap(region.width, region.height, Bitmap.Config.ARGB_8888)
        try {
            expected.eraseColor(Color.WHITE)
            val wholeWidth = region.width / region.widthFraction
            val wholeHeight = region.height / region.heightFraction
            Canvas(expected).drawPicture(picture, RectF(-region.left * wholeWidth, -region.top * wholeHeight,
                (1f - region.left) * wholeWidth, (1f - region.top) * wholeHeight))
            return expected
        } catch (failure: Throwable) { expected.recycle(); throw failure }
    }

    private fun assertRegion(fixture: Fixture, baseWidth: Int, baseHeight: Int, region: PageRegion) {
        val expected = expectedFromBase(fixture, baseWidth, baseHeight, region)
        try {
            val tile = fixture.graphic.rasterRegion(region, baseWidth, baseHeight, CancellationSignal())
            try {
                assertEquals(region.width, tile.width)
                assertEquals(region.height, tile.height)
                assertTrue(tile.width.toLong() * tile.height <= PageRegion.MAX_PIXELS)
                assertArrayEquals("Detail keeps the already-resolved base plane", pixels(expected), pixels(tile))
            } finally { tile.recycle() }
        } finally { expected.recycle() }
    }

    private fun assertFit(fixture: Fixture, baseWidth: Int) {
        val base = fixture.graphic.raster(baseWidth, CancellationSignal())
        try {
            val region = PageRegion(0f, 0f, 1f, 1f, base.width, base.height)
            val tile = fixture.graphic.rasterRegion(region, base.width, base.height, CancellationSignal())
            try { assertArrayEquals("Fit matches the existing whole raster exactly", pixels(base), pixels(tile)) }
            finally { tile.recycle() }
            assertFalse("A region does not take ownership of the base", base.isRecycled)
        } finally { base.recycle() }
    }

    @Test fun fitTwoAndFourTimesDetailKeepsBaseDiagramCoordinates() {
        val fixture = fixture()
        assertFit(fixture, 400)
        assertRegion(fixture, 400, 200, PageRegion(.25f, .25f, .75f, .75f, 400, 200))
        assertRegion(fixture, 400, 200, PageRegion(.375f, .375f, .625f, .625f, 400, 200))
    }

    @Test fun fractionalAspectThinStrokesAndTextKeepPublishedBasePlacement() {
        for (alignment in listOf("xMaxYMin meet", "xMinYMax slice")) {
            val fixture = Fixture("""<svg xmlns="http://www.w3.org/2000/svg" width="400" height="201"
                viewBox="17 29 400 201" preserveAspectRatio="$alignment">
                <rect x="17" y="29" width="400" height="201" fill="#ffffff"/>
                <path d="M17 54.5 H417 M17 228.5 H417 M119.5 29 V230" stroke="#000000" stroke-width="0.75"/>
                <text x="32" y="90" font-family="sans-serif" font-size="30" fill="#000000">Detail 2x 4x</text>
                <rect x="217" y="130" width="100" height="99" fill="#0000ff"/>
            </svg>""", 400f, 201f)
            assertFit(fixture, 101) // Existing rounded whole page is 101x51.
            assertFit(fixture, 102) // A102x52 base must not be re-laid out as raster(204)=204x103.
            for ((width, height) in listOf(101 to 51, 102 to 52)) {
                assertRegion(fixture, width, height, PageRegion(.5f, 0f, 1f, .5f, width, height))
                assertRegion(fixture, width, height, PageRegion(.25f, .5f, .5f, .75f, width, height))
                // Adjacent requests may round their sampling sizes independently; layout stays at this base.
                assertRegion(fixture, width, height, PageRegion(0f, .25f, .5f, .75f, 311, 157))
                assertRegion(fixture, width, height, PageRegion(.5f, .25f, 1f, .75f, 312, 158))
                assertRegion(fixture, width, height, PageRegion(.125f, .25f, .625f, .75f, 317, 161))
            }
        }
    }

    @Test fun nonzeroViewBoxOriginAndAuthoredLetterboxSurviveDetail() {
        val fixture = fixture("100 50 200 200", """
            <rect x="100" y="50" width="200" height="200" fill="#ff0000"/>
            <rect x="140" y="90" width="120" height="120" fill="#0000ff"/>
        """)
        val region = PageRegion(0f, 0f, .5f, 1f, 400, 400)
        assertRegion(fixture, 400, 200, region)
        val tile = fixture.graphic.rasterRegion(region, 400, 200, CancellationSignal())
        try {
            assertEquals(Color.WHITE, tile.getPixel(20, 200))
            assertEquals(Color.BLUE, tile.getPixel(350, 200))
        } finally { tile.recycle() }
    }

    @Test fun adjacentTilesAndViewportEdgesKeepClippingAndArrowCoordinates() {
        val fixture = fixture(body = """
            <rect x="-100" y="-100" width="600" height="400" fill="#ff0000"/>
            <path d="M0 100 H400 M380 90 L400 100 L380 110" fill="none" stroke="#000000" stroke-width="2"/>
            <rect x="198" y="0" width="4" height="200" fill="#0000ff"/>
        """)
        assertRegion(fixture, 400, 200, PageRegion(0f, 0f, .5f, 1f, 400, 400))
        assertRegion(fixture, 400, 200, PageRegion(.5f, 0f, 1f, 1f, 400, 400))
        assertRegion(fixture, 400, 200, PageRegion(.75f, .25f, 1f, .75f, 200, 200))
    }

    @Test fun wideAndTallDiagramsReturnOnlyTheirBoundedDetail() {
        for ((width, height) in listOf(2000 to 50, 50 to 2000)) {
            val fixture = Fixture("""<svg xmlns="http://www.w3.org/2000/svg" width="$width" height="$height" viewBox="0 0 $width $height">
                <rect width="$width" height="$height" fill="#00ff00"/>
                <rect x="${width / 2}" y="${height / 2}" width="${width / 2}" height="${height / 2}" fill="#0000ff"/>
            </svg>""", width.toFloat(), height.toFloat())
            val region = if (width > height) PageRegion(.25f, 0f, .75f, 1f, 1000, 50)
                else PageRegion(0f, .25f, 1f, .75f, 50, 1000)
            assertRegion(fixture, width, height, region)
        }
    }

    @Test fun nonfiniteScaleAndInvalidBaseDimensionsAreRejected() {
        val graphic = fixture().graphic
        val tiny = PageRegion(0f, 0f, Float.MIN_VALUE, 1f, 4, 4)
        assertThrows(IOException::class.java) { graphic.rasterRegion(tiny, 400, 200, CancellationSignal()) }
        val region = PageRegion(0f, 0f, 1f, 1f, 4, 4)
        for ((width, height) in listOf(0 to 200, 4097 to 200, 400 to 8193, 4096 to 4096)) {
            assertThrows(IOException::class.java) { graphic.rasterRegion(region, width, height, CancellationSignal()) }
        }
        assertThrows(IOException::class.java) {
            DiagramGraphic("<svg/>", Float.NaN, 200f).rasterRegion(region, 400, 200, CancellationSignal())
        }
    }

    @Test fun cancelledAndInvalidRequestsReturnNoBitmapAndPreserveCallerOwnership() {
        val region = PageRegion(.25f, .25f, .75f, .75f, 400, 200)
        val graphic = fixture().graphic
        val retained = graphic.rasterRegion(region, 400, 200, CancellationSignal())
        try {
            val expected = pixels(retained)
            // Deterministic early cancellation only: no claim of interruption inside SVG drawing
            // or runtime observation of the catch-path's private intermediate bitmap recycling.
            assertThrows(OperationCanceledException::class.java) {
                graphic.rasterRegion(region, 400, 200, CancellationSignal().apply { cancel() })
            }
            assertThrows(IOException::class.java) {
                DiagramGraphic("not SVG", 400f, 200f).rasterRegion(region, 400, 200, CancellationSignal())
            }
            assertFalse(retained.isRecycled)
            assertArrayEquals(expected, pixels(retained))
            val next = graphic.rasterRegion(region, 400, 200, CancellationSignal())
            try { assertNotSame(retained, next); assertFalse(next.isRecycled); assertArrayEquals(expected, pixels(next)) }
            finally { next.recycle() }
            assertFalse(retained.isRecycled)
        } finally { retained.recycle() }
    }

    /** A real retained snapshot/plan chain; no font bytes are loaded or Typeface mocked. */
    private fun capturedPlan(onLastRelease: () -> Unit): DiagramFontPlan {
        val directory = File("owned-unread-diagram-fonts")
        val sha = "b".repeat(64)
        val face = ManagedFontFace(File(directory, "unused.ttf"), sha,
            FontFaceMetadata("Owned baseline", "Regular", 400, false, 0))
        return DocumentFontSnapshot("a".repeat(64), directory, File(directory, "manifest"),
            listOf(face), onLastRelease).use { snapshot ->
            DiagramFontPlan.capture(snapshot, DiagramFontPolicy(listOf(face.metadata.family)),
                mapOf(sha to setOf(DiagramFontOrigin.BUNDLED)))
        }
    }

    private fun capturedFonts(onLastRelease: () -> Unit): DiagramTypefaceResolver =
        capturedPlan(onLastRelease).use { DiagramTypefaceResolver.create(it, emptySet()) {} }

    @Test fun retainedHandlesAndBothRasterLoansKeepCapturedFontsAliveUntilDrawCompletes() {
        for (region in listOf(false, true)) {
            val releases = AtomicInteger()
            val callbackCount = AtomicInteger()
            val releasedDuringDraw = AtomicInteger(-1)
            val fonts = capturedFonts { releases.incrementAndGet() }
            var retained: DiagramGraphic? = null
            val original = DiagramGraphic(fixture().svg, 400f, 200f,
                onRasterReady = {
                    callbackCount.incrementAndGet()
                    // The row/session's last external handle retires while the raster loan owns it.
                    requireNotNull(retained).close()
                    releasedDuringDraw.set(releases.get())
                }, fonts = fonts)
            var bitmap: Bitmap? = null
            try {
                val owned = original.retain().also { retained = it }
                original.close()
                assertEquals(0, releases.get())
                assertThrows(IllegalStateException::class.java) { original.retain().use { } }
                bitmap = if (region) owned.rasterRegion(PageRegion(0f, 0f, 1f, 1f, 400, 200),
                    400, 200, CancellationSignal()) else owned.raster(400, CancellationSignal())
                assertEquals(1, callbackCount.get())
                assertEquals("Final external close cannot release the in-flight raster's fonts", 0, releasedDuringDraw.get())
                assertEquals("The last internal loan releases exactly once", 1, releases.get())
                assertFalse(bitmap.isRecycled)
                assertEquals(Color.RED, bitmap.getPixel(30, 30))
                assertEquals(Color.BLUE, bitmap.getPixel(350, 30))
                assertThrows(IllegalStateException::class.java) { owned.retain().use { } }
                owned.close(); original.close()
                assertEquals(1, releases.get())
                assertFalse("Closing handles cannot take the published bitmap", bitmap.isRecycled)
            } finally {
                bitmap?.takeUnless { it.isRecycled }?.recycle()
                retained?.close()
                original.close(); fonts.close()
            }
        }
    }

    @Test fun rejectedFinalFontReleaseRecyclesSuccessfulUnpublishedRasterLoan() {
        // App-private ownership seam only. Public SVG/region draws are covered separately above.
        val loan = DiagramGraphic::class.java.getDeclaredMethod("rasterLoan", kotlin.jvm.functions.Function1::class.java)
            .apply { isAccessible = true }
        val releases = AtomicInteger()
        val failure = IOException("Owned final font release failure")
        val fonts = capturedFonts { releases.incrementAndGet(); throw failure }
        val graphic = DiagramGraphic(fixture().svg, 400f, 200f, fonts = fonts)
        val completed = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
        try {
            val draw: (DiagramGraphic) -> Bitmap = { owned ->
                assertNotSame(graphic, owned)
                graphic.close()
                assertEquals("The internal loan is still alive", 0, releases.get())
                completed
            }
            val rejected = assertThrows(InvocationTargetException::class.java) { loan.invoke(graphic, draw) }
            assertSame(failure, rejected.targetException)
            assertEquals(1, releases.get())
            assertTrue("A successfully drawn bitmap rejected before handoff is recycled", completed.isRecycled)
            graphic.close(); fonts.close()
            assertEquals(1, releases.get())
        } finally {
            completed.takeUnless { it.isRecycled }?.recycle()
            graphic.close(); fonts.close()
        }
    }

    @Test fun nativeSessionSharesOneCapturedPlanAcrossBothEnginesUntilItsOwnersClose() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        for (engines in listOf(listOf("mermaid", "dot"), listOf("dot", "mermaid"))) {
            val acquisitions = AtomicInteger()
            val releases = AtomicInteger()
            val calls = mutableListOf<Pair<String, String>>()
            val modes = mutableListOf<DiagramSelectionMode>()
            val loans = mutableListOf<DiagramFontPlan>()
            val owner = NativeDiagramRenderSession(context = context,
                acquirePlan = { acquisitions.incrementAndGet(); capturedPlan { releases.incrementAndGet() } },
                renderNative = { _, _, engine, signal, plan, selectionMode ->
                    signal.throwIfCanceled()
                    val loan = requireNotNull(plan)
                    calls += engine to loan.fingerprint
                    modes += selectionMode
                    loans += loan
                    val fonts = DiagramTypefaceResolver.create(loan, emptySet()) {}
                    DiagramGraphic(fixture().svg, 400f, 200f, fonts = fonts)
                })
            var first: DiagramGraphic? = null
            var second: DiagramGraphic? = null
            try {
                first = owner.render("owned first ${engines[0]} layout", engines[0], CancellationSignal())
                second = owner.render("owned second ${engines[1]} layout", engines[1], CancellationSignal(),
                    selectionMode = DiagramSelectionMode.SELECTION)
                assertEquals("Either first engine captures one shared plan", 1, acquisitions.get())
                assertEquals(engines, calls.map { it.first })
                assertEquals(listOf(DiagramSelectionMode.NONE, DiagramSelectionMode.SELECTION), modes)
                assertEquals("Both layouts use the same captured font identity", calls[0].second, calls[1].second)
                for (loan in loans) assertThrows(IllegalStateException::class.java) { loan.retain().use {} }
                owner.close(); owner.close()
                assertEquals("Graphics retain independent font leases", 0, releases.get())
                for (engine in engines) assertThrows(OperationCanceledException::class.java) {
                    owner.render("owned closed layout", engine, CancellationSignal()).use {}
                }
                assertEquals(2, calls.size)
                requireNotNull(first).close(); first = null
                assertEquals(0, releases.get())
                requireNotNull(second).raster(400, CancellationSignal()).also { bitmap ->
                    try { assertEquals(Color.BLUE, bitmap.getPixel(350, 30)) } finally { bitmap.recycle() }
                }
                requireNotNull(second).close(); second = null
                assertEquals("The final graphic releases the captured snapshot once", 1, releases.get())
            } finally {
                try { first?.close() } finally {
                    try { second?.close() } finally { owner.close() }
                }
            }
        }
    }

    @Test fun nativeSessionPropagatesTypedFailuresWithoutAnImplicitAlternateAttempt() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        for (engine in listOf("mermaid", "dot")) for (failure in listOf(
            DiagramSourceException("Owned source failure"), IOException("Owned native failure"))) {
            val calls = AtomicInteger()
            val acquisitions = AtomicInteger()
            val releases = AtomicInteger()
            NativeDiagramRenderSession(context = context,
                acquirePlan = { acquisitions.incrementAndGet(); capturedPlan { releases.incrementAndGet() } },
                renderNative = { _, _, _, _, _, _ -> calls.incrementAndGet(); throw failure }).use { owner ->
                val actual = assertThrows(failure.javaClass) {
                    owner.render("owned failing source", engine, CancellationSignal()).use {}
                }
                assertSame("Native failure classification and cause remain intact", failure, actual)
                assertEquals("Failure must not silently retry another renderer", 1, calls.get())
                assertEquals(1, acquisitions.get())
                assertEquals(0, releases.get())
            }
            assertEquals(1, releases.get())
        }
    }

    @Test fun cancellationOrOwnerCloseDuringAcquisitionRetiresTheUnpublishedPlan() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        for (engine in listOf("mermaid", "dot")) for (closeOwner in listOf(false, true)) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val acquisitionEntered = AtomicBoolean()
            val releases = AtomicInteger()
            val calls = AtomicInteger()
            val signal = CancellationSignal()
            val worker = Executors.newSingleThreadExecutor()
            val owner = NativeDiagramRenderSession(context = context,
                acquirePlan = {
                    acquisitionEntered.set(true)
                    entered.countDown()
                    release.await()
                    // Return despite cancellation/close: publication must recheck current ownership.
                    capturedPlan { releases.incrementAndGet() }
                },
                renderNative = { _, _, _, _, _, _ ->
                    calls.incrementAndGet()
                    throw AssertionError("An unpublished plan must not reach native layout")
                })
            val pending = worker.submit<DiagramGraphic> {
                try { owner.render("owned pending $engine layout", engine, signal) }
                finally { entered.countDown() }
            }
            try {
                entered.await()
                assertTrue("The owned worker entered acquisition", acquisitionEntered.get())
                if (closeOwner) owner.close() else signal.cancel()
                release.countDown()
                val thrown = assertThrows(ExecutionException::class.java) { pending.get().use {} }
                assertTrue(thrown.cause is OperationCanceledException)
                assertEquals(0, calls.get())
                assertEquals("The rejected late acquisition releases exactly once", 1, releases.get())
                owner.close()
                assertEquals(1, releases.get())
            } finally {
                release.countDown()
                try {
                    try { pending.get().close() } catch (_: ExecutionException) { }
                } finally {
                    try { owner.close() } finally { worker.shutdown() }
                }
            }
        }
    }

    @Test fun cancellationOrOwnerCloseRejectsALateNativeGraphicWithoutReleasingItsInFlightFonts() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        for (engine in listOf("mermaid", "dot")) for (closeOwner in listOf(false, true)) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val nativeEntered = AtomicBoolean()
            val acquisitions = AtomicInteger()
            val releases = AtomicInteger()
            val lateGraphic = java.util.concurrent.atomic.AtomicReference<DiagramGraphic?>()
            val signal = CancellationSignal()
            val worker = Executors.newSingleThreadExecutor()
            val owner = NativeDiagramRenderSession(context = context,
                acquirePlan = { acquisitions.incrementAndGet(); capturedPlan { releases.incrementAndGet() } },
                renderNative = { _, _, _, _, plan, _ ->
                    val loan = requireNotNull(plan)
                    nativeEntered.set(true)
                    entered.countDown()
                    release.await()
                    // The request loan must still support a result after the session owner retires.
                    val fonts = DiagramTypefaceResolver.create(loan, emptySet()) {}
                    DiagramGraphic(fixture().svg, 400f, 200f, fonts = fonts).also(lateGraphic::set)
                })
            val pending = worker.submit<DiagramGraphic> {
                try { owner.render("owned late $engine result", engine, signal) }
                finally { entered.countDown() }
            }
            try {
                entered.await()
                assertTrue("The actual native callback must own the request loan", nativeEntered.get())
                assertEquals(1, acquisitions.get())
                if (closeOwner) owner.close() else signal.cancel()
                assertEquals("A live native request still retains the captured fonts", 0, releases.get())
                release.countDown()
                val failure = assertThrows(ExecutionException::class.java) { pending.get().use {} }
                assertTrue(failure.cause is OperationCanceledException)
                assertThrows(IllegalStateException::class.java) { requireNotNull(lateGraphic.get()).retain().use {} }
                assertEquals("Cancellation alone leaves the open session's plan alive", if (closeOwner) 1 else 0, releases.get())
                owner.close(); owner.close()
                assertEquals("Rejected output and the final owner release the snapshot once", 1, releases.get())
            } finally {
                release.countDown()
                try {
                    try { pending.get().close() } catch (_: ExecutionException) { }
                } finally {
                    try { lateGraphic.get()?.close() }
                    finally { try { owner.close() } finally { worker.shutdown() } }
                }
            }
        }
    }

    @Test fun nativeFontUsageMustMatchTheCapturedPlanBeforeFreshOrCachedGraphicAdmission() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        for (engine in listOf("mermaid", "dot")) {
            val releases = AtomicInteger()
            val directory = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "owned-font-usage-").toFile()
            val plan = try { capturedPlan { releases.incrementAndGet() } }
                catch (failure: Throwable) { directory.deleteRecursively(); throw failure }
            val svgFile = File(directory, "layout.svg")
            val resultFile = File(directory, "result.json")
            var first: DiagramGraphic? = null
            var cached: DiagramGraphic? = null
            fun differentHash(value: String): String = (if (value[0] == 'a') "b" else "a") + value.drop(1)
            fun usage(generation: String = plan.generation, fingerprint: String = plan.fingerprint,
                aliases: List<String> = emptyList()): JSONObject = JSONObject()
                .put("version", 1).put("scope", "OBSERVED_DIAGRAM_SPANS")
                .put("generation", generation).put("planFingerprint", fingerprint)
                .put("usedAliases", JSONArray(aliases)).put("observations", JSONArray()).put("truncated", false)
            fun read(report: JSONObject?, signal: CancellationSignal = CancellationSignal(), marker: Any? = null): DiagramLayoutResult {
                val metadata = JSONObject().put("ok", true).put("width", 400).put("height", 200)
                    .put("semanticGraph", JSONObject().put("version", 1).put("status", "unavailable")
                        .put("reason", "unsupported_diagram"))
                report?.let { metadata.put("fontUsage", it) }
                marker?.let { metadata.put("rasterFontsUnused", it) }
                resultFile.writeText(metadata.toString())
                return NativeDiagramOutput.read(0, svgFile, resultFile) { signal.throwIfCanceled() }
            }
            try {
                svgFile.writeText(fixture().svg)
                // Parser shape errors and plan-context errors are different boundaries.
                assertThrows(IOException::class.java) { read(usage().put("generation", "invalid")) }
                assertThrows(OperationCanceledException::class.java) {
                    read(usage(), CancellationSignal().apply { cancel() })
                }
                for (marker in listOf(null, false, "true", 1, JSONObject.NULL, true)) {
                    val parsed = requireNotNull(read(usage(), marker = marker).fontUsage)
                    assertEquals(marker == true, parsed.rasterFontsUnused)
                }
                val missing = read(null)
                assertNull("The output parser has no requested-plan context", missing.fontUsage)
                val unknownAlias = "alldoc-font-" + differentHash(plan.faces.first().alias.removePrefix("alldoc-font-"))
                assertFalse(plan.faces.any { it.alias == unknownAlias })
                val invalid = listOf(
                    "missing" to missing,
                    "generation" to read(usage(generation = differentHash(plan.generation))),
                    "fingerprint" to read(usage(fingerprint = differentHash(plan.fingerprint))),
                    "alias" to read(usage(aliases = listOf(unknownAlias))),
                    "proved-unknown-alias" to read(usage(aliases = listOf(unknownAlias)), marker = true),
                )
                for ((kind, output) in invalid) {
                    val calls = AtomicInteger()
                    val backend = object : DiagramLayoutBackend {
                        override val identity = DiagramBackendIdentity("owned-font-usage-$engine-$kind", "1", 1, 1)
                        override fun layout(request: DiagramLayoutRequest, signal: CancellationSignal): DiagramLayoutResult {
                            calls.incrementAndGet()
                            assertEquals(plan.fingerprint, requireNotNull(request.fontPlan).fingerprint)
                            return output
                        }
                    }
                    val source = "owned $engine $kind ${directory.name}"
                    val lookup = requireNotNull(DiagramSvgReuse.probe(context, source, engine,
                        DiagramLayoutIdentity(backend.identity, plan.fingerprint)))
                    assertNull(lookup.cached())
                    assertThrows(IOException::class.java) {
                        DiagramRenderer.renderWithBackend(context, source, engine, CancellationSignal(), backend, plan).use {}
                    }
                    assertEquals(1, calls.get())
                    assertNull("Rejected usage must not enter the reusable cache", lookup.cached())
                    if (kind == "fingerprint") {
                        // Seed one stale report through the existing cache seam; no native call produced it.
                        val publish = requireNotNull(lookup.publisher(output.svg, output.width, output.height,
                            output.semantics.describe(), null, output.fontUsage))
                        publish(CancellationSignal())
                        assertSame(output.fontUsage, requireNotNull(lookup.cached()).fontUsage)
                        assertThrows(IOException::class.java) {
                            DiagramRenderer.renderWithBackend(context, source, engine, CancellationSignal(), backend, plan).use {}
                        }
                        assertEquals("A mismatched cached report is rejected before another native dispatch", 1, calls.get())
                    }
                    plan.retain().use {}
                    assertEquals("Rejected request cannot close its caller's plan", 0, releases.get())
                }
                val observed = if (engine == "mermaid") listOf(plan.faces.first().alias) else emptyList()
                val matching = read(usage(aliases = observed), marker = if (engine == "mermaid") true else null)
                assertEquals(plan.generation, requireNotNull(matching.fontUsage).generation)
                assertEquals(plan.fingerprint, matching.fontUsage!!.planFingerprint)
                assertEquals(observed.toSet(), matching.fontUsage!!.usedAliases)
                val calls = AtomicInteger()
                val backend = object : DiagramLayoutBackend {
                    override val identity = DiagramBackendIdentity("owned-font-usage-$engine-matching", "1", 1, 1)
                    override fun layout(request: DiagramLayoutRequest, signal: CancellationSignal): DiagramLayoutResult {
                        calls.incrementAndGet()
                        return matching
                    }
                }
                val unrequestedSource = "owned $engine unrequested ${directory.name}"
                val unrequestedLookup = requireNotNull(DiagramSvgReuse.probe(context, unrequestedSource, engine,
                    DiagramLayoutIdentity(backend.identity, null)))
                assertThrows(IOException::class.java) {
                    DiagramRenderer.renderWithBackend(context, unrequestedSource, engine, CancellationSignal(), backend).use {}
                }
                assertNull(unrequestedLookup.cached())
                assertEquals(1, calls.get())
                val source = "owned $engine accepted ${directory.name}"
                val lookup = requireNotNull(DiagramSvgReuse.probe(context, source, engine,
                    DiagramLayoutIdentity(backend.identity, plan.fingerprint)))
                first = DiagramRenderer.renderWithBackend(context, source, engine, CancellationSignal(), backend, plan)
                val bitmap = requireNotNull(first).raster(400, CancellationSignal())
                try { assertEquals(Color.RED, bitmap.getPixel(30, 30)) } finally { bitmap.recycle() }
                assertEquals(2, calls.get())
                val cachedUsage = requireNotNull(requireNotNull(lookup.cached()).fontUsage)
                assertEquals(plan.fingerprint, cachedUsage.planFingerprint)
                assertEquals(observed.toSet(), cachedUsage.usedAliases)
                assertEquals(engine == "mermaid", cachedUsage.rasterFontsUnused)
                cached = DiagramRenderer.renderWithBackend(context, source, engine, CancellationSignal(), backend, plan)
                assertEquals("Accepted captured-font SVG reuses the existing native result", 2, calls.get())
                assertNotSame(first, cached)
                plan.close()
                assertEquals("Both Graphics independently retain the accepted captured plan", 0, releases.get())
                requireNotNull(first).close(); first = null
                assertEquals(0, releases.get())
                requireNotNull(cached).raster(400, CancellationSignal()).also { replay ->
                    try { assertEquals(Color.BLUE, replay.getPixel(350, 30)) } finally { replay.recycle() }
                }
                requireNotNull(cached).close(); cached = null
                assertEquals(1, releases.get())
            } finally {
                try { first?.close() }
                finally {
                    try { cached?.close() }
                    finally { try { plan.close() } finally { directory.deleteRecursively() } }
                }
            }
        }
    }

    private fun diagramCluster(start: Int, end: Int, left: Double = .1, top: Double = .1,
        right: Double = .3, bottom: Double = .2, rtl: Boolean = false): JSONObject = JSONObject()
        .put("start", start).put("end", end).put("left", left).put("top", top)
        .put("right", right).put("bottom", bottom).put("rtl", rtl)

    private fun diagramGeometryWire(text: String = "ab", rows: JSONArray = JSONArray()
        .put(diagramCluster(0, text.length))): JSONObject = JSONObject()
        .put("version", 1).put("status", "available").put("scope", "RENDERED_LABELS")
        .put("order", "PAINT_ORDER").put("reasons", JSONArray()).put("text", text).put("clusters", rows)
        .put("viewBox", JSONArray().put(-10.0).put(20.0).put(400.0).put(200.0))

    @Test fun selectedErEntityShadowQualifiesOnlyItsOwnResolvedRasterAndKeepsTheOffscreenFallback() {
        val names = listOf("CUSTOMER", "places", "ORDER", "contains", "LINE_ITEM")
        val text = names.joinToString("\n")
        fun wire(value: String, rows: JSONArray) = diagramGeometryWire(value, rows)
            .put("viewBox", JSONArray(listOf(0, 0, 100, 100))).put("status", "partial")
            .put("reasons", JSONArray().put("coverage_unverified"))
        val rows = JSONArray()
        var offset = 0
        names.forEachIndexed { i, name ->
            rows.put(diagramCluster(offset, offset + name.length, .20, .20 + .12*i, .30, .30 + .12*i))
            offset += name.length + 1
        }
        val base = DiagramTextGeometry.read(wire("LINE_ITEM", JSONArray().put(diagramCluster(0, 9, .20, .68, .30, .78))))
        val candidate = wire(text, rows).put("order", "ER_ORDER")
        val entity = "merman-entity-LINE_ITEM-2"
        val proof = JSONObject().put("version", 1).put("geometry", candidate).put("minVectorGap", 5)
            .put("checks", JSONArray().put(JSONObject().put("owner", entity).put("bounds", JSONArray(listOf(.2,.2,.3,.3)))))
        val signal = CancellationSignal()
        capturedPlan {}.use { plan ->
            val request = DiagramLayoutRequest("erDiagram\nCUSTOMER ||--o{ ORDER : places\nORDER ||--|{ LINE_ITEM : contains",
                "mermaid", 100L, plan, DiagramSelectionMode.SELECTION)
            assertThrows(IOException::class.java) { DiagramTextGeometry.read(candidate, request) }
            assertThrows(IOException::class.java) { base.withNodeViewport(proof, request.copy(source = "classDiagram"), DiagramTextGeometry.ViewportFamily.ER) }
            val markdown = app.smallthingz.alldoc.core.MarkdownDocument.parse("Before\n\n```mermaid\n${request.source}\n```\n\nAfter")
            val first = MarkdownRangePoint(0)
            val last = MarkdownRangePoint(markdown.plainText.length)
            fun checkEnclosing(labels: PageText?, expected: String?) {
                for ((a, b) in listOf(first to last, last to first)) {
                    assertEquals(expected, renderedMarkdownCopy(markdown.plainText, markdown.diagrams(), a, b,
                        { labels?.let { MarkdownRangeLabels(it.text, it.complete) } }, 100))
                }
            }
            checkEnclosing(null, null)
            val painted = JSONObject(proof.toString())
            painted.getJSONObject("geometry").put("order", "PAINT_ORDER")
            assertSame(base, base.withNodeViewport(painted, request, DiagramTextGeometry.ViewportFamily.ER))
            fun verify(x: Int, owner: String, prefix: String, expected: String, completeInventory: Boolean = false) {
                val packet = JSONObject(proof.toString())
                val otherOwners = listOf("merman-entity-CUSTOMER-0", "merman-entity-ORDER-1")
                if (completeInventory) {
                    val checks = JSONArray()
                    (otherOwners + entity).forEachIndexed { index, id ->
                        for (row in listOf(1, 3) + (0 until index).map { 2 * it }) {
                            val y = .20 + row * .12
                            checks.put(JSONObject().put("owner", id).put("bounds", JSONArray(listOf(.2, y, .3, y + .1))))
                        }
                    }
                    packet.put("checks", checks).put("completeWhenClear", true).put("completeMinVectorGap", 3)
                    val truncated = JSONObject(packet.toString()).apply { getJSONArray("checks").remove(0) }
                    assertNull(base.withNodeViewport(truncated, request, DiagramTextGeometry.ViewportFamily.ER)
                        .classViewport?.geometry?.completeMinVectorGap)
                }
                val measured = base.withNodeViewport(packet, request, DiagramTextGeometry.ViewportFamily.ER)
                val complete = completeInventory && expected == text
                val shell = """<rect class="basic label-container" x="$x" y="18" width="9" height="15" style="filter:drop-shadow(1px 2px 2px rgba(185,185,185,1))"/>"""
                val extraShells = if (!completeInventory) "" else otherOwners.joinToString("") { id ->
                    """<g id="$id" class="node default" data-look="neo">${shell.replace("x=\"$x\"", "x=\"80\"")}<g class="label"/></g>"""
                }
                val svg = """<svg xmlns="http://www.w3.org/2000/svg" width="100" height="100" viewBox="0 0 100 100"><path fill="black" d="M20 20 h10 v10 h-10Z"/>$extraShells<g id="$owner" class="node default" data-look="neo">$prefix$shell<g class="label"/></g></svg>"""
                DiagramGraphic(svg, 100f, 100f, textGeometry = measured).use { graphic ->
                    val ordinary = graphic.raster(100, signal)
                    try {
                        val selected = graphic.rasterWithLabels(100, signal)
                        try {
                            assertTrue(ordinary.sameAs(selected.bitmap))
                            val labels = requireNotNull(selected.labels)
                            assertEquals(expected, labels.text)
                            assertEquals(complete, labels.complete)
                            if (expected == text) for ((start, end) in listOf(PointF(.2f,.2f) to PointF(.3f,.77f),
                                PointF(.3f,.77f) to PointF(.2f,.2f))) {
                                assertEquals(text, nativePageRangeSelection(0, labels, start, end)?.text)
                            }
                        } finally { selected.bitmap.recycle() }
                    } finally { ordinary.recycle() }
                    assertEquals("LINE_ITEM", graphic.labelsForViewport(100, signal)?.text)
                    val whole = requireNotNull(graphic.labelsForMarkdownCopy(100, true, signal))
                    assertEquals(if (complete) text else "LINE_ITEM", whole.text)
                    assertEquals(complete, whole.complete)
                    checkEnclosing(whole, if (complete) "Before\n\nCUSTOMER\nplaces\nORDER\ncontains\nLINE_ITEM\n\nAfter" else null)
                    if (complete) {
                        // The actual shadow can clear at this fit while tighter own-clip clearance fails.
                        val tooSmall = graphic.labelsForMarkdownCopy(60, true, signal)
                        assertNull(tooSmall)
                        checkEnclosing(tooSmall, null)
                        val cancelled = CancellationSignal().apply { cancel() }
                        assertThrows(android.os.OperationCanceledException::class.java) {
                            graphic.labelsForMarkdownCopy(100, true, cancelled)
                        }
                        val smaller = graphic.rasterWithLabels(60, signal)
                        try {
                            val labels = requireNotNull(smaller.labels)
                            assertEquals(text, labels.text)
                            assertFalse(labels.complete)
                        } finally { smaller.bitmap.recycle() }
                    }
                }
            }
            verify(70, entity, "", text)
            verify(70, entity, "", text, completeInventory = true)
            verify(32, entity, "", "LINE_ITEM", completeInventory = true)
            verify(70, "merman-entity-UNKNOWN-2", "", "LINE_ITEM", completeInventory = true)
            verify(32, entity, "", "LINE_ITEM")
            verify(70, "merman-entity-ORDER-1", "", "LINE_ITEM")
            verify(70, entity, "<g/>", "LINE_ITEM")
        }
    }

    @Test fun stateKeepsTransitionAndNodeOccurrencesBoundToTheExactClearedRaster() {
        val assets = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().context.assets
        fun asset(name: String) = assets.open("state-basic/$name").bufferedReader().use { it.readText() }
        val meta = JSONObject(asset("result.json"))
        val input = asset("input.mmd")
        val vector = asset("layout.svg")
        val signal = CancellationSignal()
        capturedPlan {}.use { plan ->
            val request = DiagramLayoutRequest(input, "mermaid", 100L, plan, DiagramSelectionMode.SELECTION)
            val baseline = DiagramTextGeometry.read(meta.getJSONObject("textGeometry"), request)
            val proof = meta.getJSONObject("stateViewportSelection")
            val family = DiagramTextGeometry.ViewportFamily.STATE
            assertNull(baseline.pageText)
            assertThrows(IOException::class.java) { DiagramTextGeometry.read(proof.getJSONObject("geometry"), request) }
            assertThrows(IOException::class.java) { baseline.withNodeViewport(proof, request.copy(source = "erDiagram"), family) }
            val missing = JSONObject(proof.toString()).apply { remove("completeWhenClear") }
            assertSame(baseline, baseline.withNodeViewport(missing, request, family))
            val selected = baseline.withNodeViewport(proof, request, family)
            // Both actual worker runs emitted the same SVG, glyph geometry and eleven shadow checks.
            val legacy = baseline.withNodeViewport(proof, request.copy(source = asset("legacy.mmd")), family)
            val currentViewport = requireNotNull(selected.classViewport)
            val legacyViewport = requireNotNull(legacy.classViewport)
            assertEquals(currentViewport.checks, legacyViewport.checks)
            assertEquals(currentViewport.geometry.pageText, legacyViewport.geometry.pageText)
            assertNull(legacy.pageText)
            fun graphic(svg: String) = DiagramGraphic(svg, meta.getDouble("width").toFloat(),
                meta.getDouble("height").toFloat(), textGeometry = selected)
            graphic(vector).use { diagram ->
                assertNull(diagram.labelsForViewport(304, signal))
                val expected = "Idle\nstart\nstop\nActive"
                val raster = diagram.rasterWithLabels(304, signal)
                try {
                    val page = requireNotNull(raster.labels)
                    assertEquals(expected, page.text)
                    assertTrue(page.complete)
                    val first = page.glyphs.first()
                    val last = page.glyphs.last()
                    val a = PointF(first.left, (first.top + first.bottom) / 2)
                    val b = PointF(last.right, (last.top + last.bottom) / 2)
                    for ((start, end) in listOf(a to b, b to a)) {
                        assertEquals(expected, nativePageRangeSelection(0, page, start, end)?.text)
                    }
                    for (word in listOf("start", "stop")) {
                        val glyph = page.glyphs.first { it.start == expected.indexOf(word) }
                        assertEquals(word, nativePageWordSelection(0, page,
                            PointF((glyph.left + glyph.right) / 2, (glyph.top + glyph.bottom) / 2))?.text)
                    }
                } finally { raster.bitmap.recycle() }
                assertEquals(expected, diagram.labelsForMarkdownCopy(304, true, signal)?.text)
                assertNull(diagram.labelsForMarkdownCopy(1, true, signal))
            }
            // A missing terminal mask cannot be replaced by the successful previous raster.
            val originalId = "merman-state-root_end-3"
            assertTrue(vector.contains(originalId))
            graphic(vector.replace(originalId, "other-end")).use { diagram ->
                assertNull(diagram.labelsForMarkdownCopy(304, true, signal))
            }
        }
    }

    @Test fun retainedFlowNodeAndEdgeScriptsCopyAsIndependentMeasuredOccurrences() {
        val assets = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().context.assets
        fun asset(name: String) = assets.open("flow-inline-script/$name").bufferedReader().use { it.readText() }
        val meta = JSONObject(asset("result.json"))
        val input = asset("input.mmd")
        val signal = CancellationSignal()
        capturedPlan {}.use { plan ->
            val request = DiagramLayoutRequest(input, "mermaid", 100L, plan, DiagramSelectionMode.SELECTION)
            val base = DiagramTextGeometry.read(meta.getJSONObject("textGeometry"), request)
            val proof = meta.getJSONObject("flowMathViewportSelection")
            val geometry = base.withNodeViewport(proof, request, DiagramTextGeometry.ViewportFamily.FLOW_MATH)
            assertSame(base, base.withNodeViewport(proof, request.copy(source = input + "\n"), DiagramTextGeometry.ViewportFamily.FLOW_MATH))
            val svg = asset("layout.svg")
            val context = ApplicationProvider.getApplicationContext<Context>()
            val dir = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "flow-math-root-").toFile()
            val result = try {
                fun read(source: String, wire: JSONObject): DiagramLayoutResult {
                    val vector = File(dir, "layout.svg").also { it.writeText(source) }
                    val metadata = File(dir, "result.json").also { it.writeText(wire.toString()) }
                    return NativeDiagramOutput.read(0, vector, metadata, request) {}
                }
                val width = meta.getDouble("width")
                val wrong = Math.nextUp(width)
                assertEquals(width.toFloat(), wrong.toFloat())
                fun changedBox(nested: Boolean): JSONObject = JSONObject(meta.toString()).also { copy ->
                    val row = if (nested) copy.getJSONObject("flowMathViewportSelection").getJSONObject("geometry")
                        else copy.getJSONObject("textGeometry")
                    row.getJSONArray("viewBox").put(2, wrong)
                }
                val partial = read(svg, changedBox(true))
                assertNull(partial.textGeometry?.classViewport)
                DiagramGraphic(partial.svg, partial.width, partial.height, textGeometry = partial.textGeometry).use {
                    val labels = requireNotNull(it.labelsForViewport(1024, signal))
                    assertEquals("Done", labels.text)
                    assertFalse(labels.complete)
                }
                assertNull(read(svg, changedBox(false)).textGeometry)
                val different = svg.replaceFirst("<svg ", "<svg data-case=\"other\" ")
                val unsupported = read(different, meta)
                assertNull(unsupported.textGeometry)
                assertEquals(different, unsupported.svg.openStream().bufferedReader().use { it.readText() })
                DiagramGraphic(unsupported.svg, unsupported.width, unsupported.height).use {
                    val bitmap = it.raster(256, signal)
                    try { assertEquals(256, bitmap.width) } finally { bitmap.recycle() }
                }
                assertNull(read("<svg", meta).textGeometry)
                val collision = read(svg, JSONObject(meta.toString()).put("configuredFlowSelection", "malformed"))
                assertEquals(DiagramTextGeometry.Order.FLOW_MATH_ORDER, collision.textGeometry?.classViewport?.geometry?.order)
                read(svg, meta)
            } finally { dir.deleteRecursively() }
            val parsed = SVG.getFromInputStream(result.svg.openStream())
            assertEquals(0x43cfc5b1, parsed.documentWidth.toRawBits())
            assertEquals(0x43cfc5b2, meta.getDouble("width").toFloat().toRawBits())
            val measured = MeasuredMathFit(parsed, requireNotNull(result.svg.mathViewport), 1024, 158)
            assertNull(diagramLabelsForRaster(parsed, geometry, 1024, 158, mathViewport = measured))
            DiagramGraphic(result.svg, result.width, result.height, textGeometry = result.textGeometry).use { graphic ->
                val fallback = requireNotNull(graphic.labelsForMarkdownCopy(256, true, signal))
                assertEquals("Done", fallback.text)
                assertFalse(fallback.complete)
                val ordinary = graphic.raster(1024, signal)
                try {
                    val selected = graphic.rasterWithLabels(1024, signal)
                    try {
                        assertTrue(ordinary.sameAs(selected.bitmap))
                        val page = requireNotNull(selected.labels)
                        assertTrue(page.complete)
                        assertEquals("x2\nx2\nDone", page.text)
                        fun check(firstOffset: Int, lastOffset: Int, expected: String) {
                            val first = page.glyphs.first { it.start == firstOffset }
                            val last = page.glyphs.last { it.end == lastOffset }
                            val a = PointF(first.left, (first.top+first.bottom)/2)
                            val b = PointF(last.right, (last.top+last.bottom)/2)
                            for ((start, end) in listOf(a to b, b to a)) assertEquals(expected,
                                nativePageRangeSelection(0, page, start, end)?.text)
                        }
                        check(0, 2, "x^2")
                        check(3, 5, "x^2")
                        check(1, 4, "2\nx")
                        check(0, 10, "x^2\nx^2\nDone")
                    } finally { selected.bitmap.recycle() }
                } finally { ordinary.recycle() }
                val document = app.smallthingz.alldoc.core.MarkdownDocument.parse("Before\n\n```mermaid\n${input.trimEnd()}\n```\n\nAfter")
                val page = requireNotNull(graphic.labelsForMarkdownCopy(1024, true, signal))
                assertEquals("Before\n\nx^2\nx^2\nDone\n\nAfter", renderedMarkdownCopy(document.plainText, document.diagrams(),
                    MarkdownRangePoint(0), MarkdownRangePoint(document.plainText.length),
                    { MarkdownRangeLabels(page.text, page.complete, page.mathStructure) }, 100))
            }
        }
    }

    @Test fun twoEmbeddedFormulasRequireBothClipsAndTheLaterShadowDuringTheSameDraw() {
        val text = "x2\nx2\nDone"
        val view = JSONArray(listOf(0, 0, 100, 100))
        fun partial(label: String, atoms: JSONArray) = diagramGeometryWire(label, atoms).put("viewBox", view)
            .put("status", "partial").put("reasons", JSONArray(listOf("coverage_unverified")))
        val shell = "merman-merman-flowchart-document-node-3"
        fun id(i: Int) = "merman-prepared-math-$i"
        val groups = JSONArray().put(JSONObject().put("kind", "scripts").put("start", 0).put("baseEnd", 1).put("lowerEnd", 1).put("end", 2))
        val spans = JSONArray()
        val clips = JSONArray()
        val atoms = JSONArray()
        for ((i, offset) in listOf(0, 3).withIndex()) {
            val x = .1 + i*.3
            spans.put(JSONObject().put("start", offset).put("end", offset+2).put("mathGroups", groups).put("mathBreaks", JSONArray()))
            clips.put(JSONObject().put("owner", id(i)).put("origin", JSONArray(listOf(x, .1)))
                .put("bounds", JSONArray(listOf(x+.02, .12, x+.1, .2))).put("localBounds", JSONArray(listOf(1, 1, 5, 5))))
            atoms.put(diagramCluster(offset, offset+1, x+.02, .16, x+.06, .2))
                .put(diagramCluster(offset+1, offset+2, x+.06, .12, x+.1, .16))
        }
        val plain = diagramCluster(0, 4, .8, .7, .9, .8)
        atoms.put(JSONObject(plain.toString()).put("start", 6).put("end", 10))
        val baseline = DiagramTextGeometry.read(partial("Done", JSONArray().put(plain)))
        val proof = JSONObject().put("version", 1).put("completeWhenClear", true).put("minVectorGap", 5)
            .put("geometry", partial(text, atoms).put("order", "FLOW_MATH_ORDER").put("mathSpans", spans)).put("clips", clips)
            .put("checks", JSONArray().put(JSONObject().put("owner", shell).put("bounds", JSONArray(listOf(.12, .12, .2, .2)))))
        val signal = CancellationSignal()
        capturedPlan {}.use { plan ->
            val request = DiagramLayoutRequest("flowchart LR\nA --> B", "mermaid", 100L, plan, DiagramSelectionMode.SELECTION)
            fun sourceHash(value: String) = java.security.MessageDigest.getInstance("SHA-256")
                .digest(value.toByteArray(Charsets.UTF_8)).toHexString()
            proof.put("sourceSha256", sourceHash(request.source))
            val family = DiagramTextGeometry.ViewportFamily.FLOW_MATH
            val alternate = request.copy(source = "%%{init: { \"flowchart\" : { \"htmlLabels\" : true } }}%%\n" + request.source)
            assertSame(baseline, baseline.withNodeViewport(proof, alternate, family))
            assertNotNull(baseline.withNodeViewport(JSONObject(proof.toString()).put("sourceSha256", sourceHash(alternate.source)),
                alternate, family).classViewport)
            assertSame(baseline, baseline.withNodeViewport(null, alternate, family))
            val geometry = baseline.withNodeViewport(proof, request, family)
            val definitions = (0..1).joinToString("") { i -> """<g id="${id(i)}"><g><g transform="translate(0 0)"><svg x="0" y="0" width="20" height="20" viewBox="0 0 10 10" overflow="hidden"><rect x="1" y="1" width="4" height="4"/></svg></g></g></g>""" }
            fun verify(secondX: Int = 40, owner: String = shell, count: Int = 1, clipWidth: Int = 20, expected: Boolean) {
                val svg = """<svg xmlns="http://www.w3.org/2000/svg" width="100" height="100" viewBox="0 0 100 100"><defs>${definitions.replace("width=\"20\"", "width=\"$clipWidth\"")}</defs>
                    <use href="#${id(0)}" transform="translate(10 10)"/>${"""<use href="#${id(1)}" transform="translate($secondX 10)"/>""".repeat(count)}
                    <g id="$owner" class="node default" data-look="neo"><rect x="75" y="65" width="20" height="20" class="basic label-container" style="filter:drop-shadow(1px 2px 2px rgba(185,185,185,1))"/><g class="label"/></g></svg>"""
                DiagramGraphic(svg, 100f, 100f, textGeometry = geometry).use { graphic ->
                    assertEquals("Done", graphic.labelsForViewport(100, signal)?.text)
                    val page = requireNotNull(graphic.labelsForMarkdownCopy(100, true, signal))
                    assertEquals(expected, page.complete)
                    if (!expected) { assertEquals("Done", page.text); return@use }
                    val rangeStart = PointF(.16f, .14f)
                    val rangeEnd = PointF(.5f, .14f)
                    for ((a, b) in listOf(rangeStart to rangeEnd, rangeEnd to rangeStart)) {
                        assertEquals("2\nx^2", nativePageRangeSelection(0, page, a, b)?.text)
                    }
                    val document = app.smallthingz.alldoc.core.MarkdownDocument.parse("Before\n\n```mermaid\n${request.source}\n```\n\nAfter")
                    val fence = document.diagrams().single()
                    // A fresh raster decodes equivalent math semantics into a distinct object.
                    val again = requireNotNull(page.mathStructure)
                    val separatelyDecoded = baseline.withNodeViewport(proof, request, family).classViewport?.geometry?.pageText?.mathStructure
                    assertNotNull(separatelyDecoded)
                    assertNotSame(again, separatelyDecoded)
                    val at = MarkdownRangePoint(fence.start, 3, text, again)
                    val there = MarkdownRangePoint(fence.start, 3, text, separatelyDecoded)
                    assertTrue(at.samePosition(there))
                    assertTrue(at.matches(text, separatelyDecoded))
                    for ((a, b) in listOf(at to there, there to at)) assertNull(renderedMarkdownCopy(document.plainText,
                        listOf(fence), a, b, { error("Collapsed range must not resolve a fence") }, 100))
                    val fallback = MarkdownRangeLabels("Done", false)
                    // Same valid UTF-16 offsets would copy Do or x^2 depending on the receiver.
                    for ((old, next) in listOf(text to fallback, "Done" to MarkdownRangeLabels(text, true, page.mathStructure))) {
                        val a = MarkdownRangePoint(fence.start, 0, old)
                        val b = MarkdownRangePoint(fence.start, 2, old)
                        assertNull(renderedMarkdownCopy(document.plainText, listOf(fence), a, b, { next }, 100))
                    }
                    val first = MarkdownRangePoint(0)
                    val last = MarkdownRangePoint(document.plainText.length)
                    for ((a, b) in listOf(first to last, last to first)) assertEquals("Before\n\nx^2\nx^2\nDone\n\nAfter",
                        renderedMarkdownCopy(document.plainText, document.diagrams(), a, b,
                            { MarkdownRangeLabels(page.text, page.complete, page.mathStructure) }, 100))
                }
            }
            verify(expected = true)
            verify(count = 0, expected = false)
            verify(count = 2, expected = false)
            verify(clipWidth = 9, expected = false)
            verify(secondX = 45, expected = false)
            verify(owner = "other-shell", expected = false)
        }
    }

    @Test fun wholeA1CopyRequiresItsActualSelectedRasterAndPartialEndpointsUseTheBaseline() {
        val assets = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().context.assets
        fun asset(name: String) = assets.open("flow-a1/$name").bufferedReader().use { it.readText() }
        val meta = JSONObject(asset("result.json"))
        val vector = asset("layout.svg")
        val signal = CancellationSignal()
        capturedPlan {}.use { plan ->
            val request = DiagramLayoutRequest(asset("input.mmd"), "mermaid", 100L, plan, DiagramSelectionMode.SELECTION)
            val baseline = DiagramTextGeometry.read(meta.getJSONObject("textGeometry"), request)
            val inventory = meta.getJSONObject("flowViewportInventory")
            val geometry = baseline.withNodeViewport(inventory, request, DiagramTextGeometry.ViewportFamily.FLOW)
            val incomplete = JSONObject(inventory.toString()).put("geometry", meta.getJSONObject("textGeometry"))
            assertSame(baseline, baseline.withNodeViewport(incomplete, request, DiagramTextGeometry.ViewportFamily.FLOW))
            DiagramGraphic(vector, meta.getDouble("width").toFloat(), meta.getDouble("height").toFloat(), textGeometry = geometry).use { graphic ->
                val expected = "Start\nReview\nDone"
                val partial = requireNotNull(graphic.labelsForMarkdownCopy(552, false, signal))
                assertEquals(expected, partial.text)
                assertFalse(partial.complete)
                val whole = requireNotNull(graphic.labelsForMarkdownCopy(552, true, signal))
                assertEquals(expected, whole.text)
                assertTrue(whole.complete)
                assertFalse(requireNotNull(graphic.labelsForViewport(552, signal)).complete)
                assertFalse(requireNotNull(graphic.labelsForMarkdownCopy(1, true, signal)).complete)
            }
        }
    }

    @Test fun classProbeReadsSameRasterShadowIncludingItsFringeAndKeepsOffscreenBaseline() {
        val viewBox = JSONArray().put(0).put(0).put(100).put(100)
        fun wire(text: String, clusters: JSONArray) = diagramGeometryWire(text, clusters).put("viewBox", viewBox)
            .put("status", "partial").put("reasons", JSONArray().put("coverage_unverified"))
        val baseline = DiagramTextGeometry.read(wire("Dog", JSONArray().put(diagramCluster(0, 3, .7, .7, .8, .8))))
        val candidate = wire("Animal\n+bark()\nDog", JSONArray().put(diagramCluster(0, 6, .20, .20, .30, .30))
            .put(diagramCluster(7, 14, .2, .4, .35, .5)).put(diagramCluster(15, 18, .7, .7, .8, .8)))
        val extension = JSONObject().put("version", 1).put("geometry", candidate).put("minVectorGap", 5.0)
            .put("checks", JSONArray().put(JSONObject().put("owner", "merman-classId-Dog-1")
                .put("bounds", JSONArray().put(.20).put(.20).put(.30).put(.30))))
        val signal = CancellationSignal()
        capturedPlan {}.use { plan ->
            val request = DiagramLayoutRequest("classDiagram\nA <|-- Dog", "mermaid", 100L, plan, DiagramSelectionMode.SELECTION)
            assertTrue(baseline.withNodeViewport(JSONObject(), request, DiagramTextGeometry.ViewportFamily.CLASS) === baseline)
            val omitted = JSONObject(extension.toString())
            omitted.getJSONObject("geometry").getJSONArray("reasons").put("resource_limit")
            assertTrue(baseline.withNodeViewport(omitted, request, DiagramTextGeometry.ViewportFamily.CLASS) === baseline)
            assertThrows(IOException::class.java) { baseline.withNodeViewport(extension, request.copy(source = "flowchart TD"), DiagramTextGeometry.ViewportFamily.CLASS) }
            val measured = baseline.withNodeViewport(extension, request, DiagramTextGeometry.ViewportFamily.CLASS)
            fun verify(x: Int, id: String, width: Int, copies: Int, expected: String) {
                val shell = """<g class="basic label-container outer-path" style="filter:drop-shadow(1px 2px 2px rgba(185,185,185,1))"><path fill="black" d="M $x 18 h 9 v 15 h -9 Z"/></g>"""
                val svg = """<svg xmlns="http://www.w3.org/2000/svg" width="100" height="100" viewBox="0 0 100 100"><path fill="black" d="M20 20 h10 v10 h-10Z"/><g id="$id" class="node default" data-look="neo">${shell.repeat(copies)}</g></svg>"""
                DiagramGraphic(svg, 100f, 100f, textGeometry = measured).use { graphic ->
                    assertEquals("Dog", graphic.labelsForViewport(width, signal)?.text)
                    val ordinary = graphic.raster(width, signal)
                    try {
                        val selected = graphic.rasterWithLabels(width, signal)
                        try {
                            assertTrue(ordinary.sameAs(selected.bitmap))
                            assertEquals(expected, selected.labels?.text)
                        } finally { selected.bitmap.recycle() }
                    } finally { ordinary.recycle() }
                    assertEquals("Dog", graphic.labelsForViewport(width, signal)?.text)
                }
            }
            verify(70, "merman-classId-Dog-1", 100, 1, "Animal\n+bark()\nDog")
            verify(32, "merman-classId-Dog-1", 100, 1, "Dog")
            verify(70, "merman-classId-Dog-1", 1, 1, "Dog")
            verify(70, "merman-classId-Other-2", 100, 1, "Dog")
            verify(70, "merman-classId-Dog-1", 100, 2, "Dog")
        }
    }

    @Test fun usecaseNoteSelectionRequiresItsOwnClearRasterOwner() {
        // Hand-built receiver packet and SVG use the retained authored note case and its CSS owner shape.
        val viewBox = JSONArray(listOf(0, 0, 100, 100))
        fun wire(value: String, rows: JSONArray) = diagramGeometryWire(value, rows).put("viewBox", viewBox)
            .put("status", "partial").put("reasons", JSONArray().put("coverage_unverified"))
        val baseline = DiagramTextGeometry.read(wire("Shared", JSONArray().put(diagramCluster(0, 6, .7, .7, .8, .8))))
        val expanded = wire("Shared\nShared", JSONArray().put(diagramCluster(0, 6, .2, .2, .3, .3))
            .put(diagramCluster(7, 13, .7, .7, .8, .8)))
        val source = "usecase-beta\ndirection LR\nTarget(Shared)\nstyle Target fill:#acf\nnote for Target \"Shared\"\n"
        val sourceHash = java.security.MessageDigest.getInstance("SHA-256").digest(source.toByteArray(Charsets.UTF_8)).toHexString()
        val noteOwner = "usecase-usecase-note-0"
        fun proof(owner: String) = JSONObject().put("version", 1).put("sourceSha256", sourceHash)
            .put("geometry", expanded).put("minVectorGap", 5.0).put("checks", JSONArray().put(
                JSONObject().put("owner", owner).put("bounds", JSONArray(listOf(.2, .2, .3, .3)))))
        val signal = CancellationSignal()
        capturedPlan {}.use { plan ->
            val family = DiagramTextGeometry.ViewportFamily.USECASE
            assertEquals("usecaseViewportSelection", family.wireKey)
            val request = DiagramLayoutRequest(source, "mermaid", 100L, plan, DiagramSelectionMode.SELECTION)
            assertSame(baseline, baseline.withNodeViewport(proof(noteOwner), request.copy(source = "$source\n"), family))
            assertSame(baseline, baseline.withNodeViewport(proof(noteOwner), request.copy(source = "classDiagram\nclass Actor"),
                DiagramTextGeometry.ViewportFamily.CLASS))
            assertSame(baseline, baseline.withNodeViewport(proof("merman-classId-Actor-0"), request, family))
            assertSame(baseline, baseline.withNodeViewport(proof("usecase-usecase-note-00"), request, family))
            assertSame(baseline, baseline.withNodeViewport(proof("usecase-usecase-note-128"), request, family))
            assertSame(baseline, baseline.withNodeViewport(proof(noteOwner).put("completeWhenClear", true), request, family))
            val geometry = baseline.withNodeViewport(proof(noteOwner), request, family)
            assertEquals("Shared\nShared", geometry.classViewport?.geometry?.pageText?.text)
            fun verify(owner: String, x: Int, expected: String) {
                val svg = """<svg xmlns="http://www.w3.org/2000/svg" id="usecase" width="100" height="100" viewBox="0 0 100 100"><style>#usecase [data-look="neo"].node .outer-path{filter:drop-shadow(1px 2px 2px rgba(185, 185, 185, 1));}</style><g id="$owner" data-look="neo" class="node default usecase-note" data-usecase-id="${owner.removePrefix("usecase-usecase-")}" data-usecase-kind="note"><g class="basic label-container outer-path"><path fill="black" d="M $x 18 h 9 v 15 h -9 Z"/></g></g></svg>"""
                DiagramGraphic(svg, 100f, 100f, textGeometry = geometry).use { graphic ->
                    assertEquals("Shared", graphic.labelsForViewport(100, signal)?.text)
                    val rendered = graphic.raster(100, signal)
                    try {
                        val selected = graphic.rasterWithLabels(100, signal)
                        try {
                            assertTrue(rendered.sameAs(selected.bitmap))
                            val labels = requireNotNull(selected.labels)
                            assertEquals(expected, labels.text)
                            assertFalse(labels.complete)
                        } finally { selected.bitmap.recycle() }
                    } finally { rendered.recycle() }
                }
            }
            verify(noteOwner, 70, "Shared\nShared")
            verify("usecase-usecase-note-1", 70, "Shared")
            verify(noteOwner, 21, "Shared")
        }
    }

    @Test fun usecaseSoftWrapCopiesTheAuthoredSpaceWithoutMeasuringIt() {
        val source = "usecase-beta\n\"note-0\"\nnote for note_0 \"Generated note\"\n"
        val sourceHash = java.security.MessageDigest.getInstance("SHA-256").digest(source.toByteArray(Charsets.UTF_8)).toHexString()
        val text = "🔷\nGenerated note"
        val viewBox = JSONArray(listOf(0, 0, 100, 100))
        fun rows(secondTop: Double = .5) = JSONArray().put(diagramCluster(0, 2, .1, .1, .2, .2))
            .put(diagramCluster(3, 12, .2, .3, .6, .4)).put(diagramCluster(13, 17, .2, secondTop, .4, .6))
        fun geometry(value: String = text, clusters: JSONArray = rows()) = diagramGeometryWire(value, clusters)
            .put("viewBox", viewBox).put("status", "partial").put("reasons", JSONArray().put("coverage_unverified"))
        fun proof(vararg offsets: Any) = JSONObject().put("version", 1).put("sourceSha256", sourceHash)
            .put("separators", JSONArray(offsets.toList()))
        val key = "usecaseSoftWraps"
        val svgNamespace = "http://www.w3.org/2000/svg"
        val usecaseVector = DiagramSvgPayload.fromString("""<svg xmlns="$svgNamespace" id="usecase" class="usecaseDiagram" aria-roledescription="usecase" viewBox="0 0 100 100"/>""")
        val classVector = DiagramSvgPayload.fromString("""<svg xmlns="$svgNamespace" id="merman" class="classDiagram" aria-roledescription="classDiagram" viewBox="0 0 100 100"/>""")
        capturedPlan {}.use { plan ->
            val request = DiagramLayoutRequest(source, "mermaid", 100L, plan, DiagramSelectionMode.SELECTION)
            val wrapped = geometry().put(key, proof(12))
            assertThrows(IOException::class.java) { DiagramTextGeometry.read(wrapped, request, usecaseVector, false) }
            assertThrows(IOException::class.java) { DiagramTextGeometry.read(wrapped, request, usecaseVector) }
            val page = requireNotNull(DiagramTextGeometry.read(wrapped, request, usecaseVector, true).pageText)
            assertEquals(text, page.text)
            assertFalse(page.complete)
            assertEquals(listOf(0 to 2, 3 to 12, 13 to 17), page.glyphs.map { it.start to it.end })
            val selection = PageSelectionContext(page, 0, text.length, 0, text.length, 0, text.length,
                100f, 100f, ByteArray(512))
            assertEquals("Generated", selection.selection(.3f, .35f, .3f, .35f)?.text)
            assertEquals("note", selection.selection(.3f, .55f, .3f, .55f)?.text)
            val both = requireNotNull(selection.selection(.21f, .35f, .39f, .55f))
            assertEquals("Generated note", both.text)
            assertEquals(listOf(0 to 9, 10 to 14), both.boxes.map { it.start to it.end })
            assertThrows(PageSelectionLimitException::class.java) { selection.selection(0f, 0f, 1f, 1f) }

            assertThrows(IOException::class.java) { DiagramTextGeometry.read(wrapped, request.copy(source = "$source\n"), usecaseVector, true) }
            assertThrows(IOException::class.java) { DiagramTextGeometry.read(geometry(), request, usecaseVector, true) }
            for (invalid in listOf(proof(11), proof("12"), proof(12.5), proof(12, 12), proof(12, 17), proof(2, 12))) {
                assertThrows(IOException::class.java) { DiagramTextGeometry.read(geometry().put(key, invalid), request, usecaseVector, true) }
            }
            assertThrows(IOException::class.java) { DiagramTextGeometry.read(geometry().put(key, proof(12).put("version", 2)), request, usecaseVector, true) }
            val classRequest = request.copy(source = "classDiagram\nclass Actor")
            val classHash = java.security.MessageDigest.getInstance("SHA-256")
                .digest(classRequest.source.toByteArray(Charsets.UTF_8)).toHexString()
            fun classProof() = proof(12).put("sourceSha256", classHash)
            assertThrows(IOException::class.java) { DiagramTextGeometry.read(geometry().put(key, classProof()), classRequest, classVector, true) }
            fun punctuationPage(right: String): PageText {
                val label = "Generated, $right"
                val authored = source.replace("Generated note", label)
                val digest = java.security.MessageDigest.getInstance("SHA-256").digest(authored.toByteArray(Charsets.UTF_8)).toHexString()
                val hits = JSONArray().put(diagramCluster(0, 9, .2, .3, .5, .4))
                    .put(diagramCluster(9, 10, .5, .3, .6, .4)).put(diagramCluster(11, label.length, .2, .5, .4, .6))
                val wire = geometry(label, hits).put(key, proof(10).put("sourceSha256", digest))
                return requireNotNull(DiagramTextGeometry.read(wire, request.copy(source = authored), usecaseVector, true).pageText)
            }
            val punctuated = punctuationPage("note")
            val contacts = PageSelectionContext(punctuated, 0, 15, 0, 15, 0, 15, 100f, 100f, ByteArray(512))
            val joined = requireNotNull(contacts.selection(.21f, .35f, .39f, .55f))
            assertEquals("Generated, note", joined.text)
            assertEquals(listOf(0 to 9, 9 to 10, 11 to 15), joined.boxes.map { it.start to it.end })
            assertEquals(",", contacts.selection(.51f, .35f, .59f, .35f)?.text)
            assertThrows(IOException::class.java) { punctuationPage("\u0308note") }
            assertThrows(IOException::class.java) { punctuationPage("\tnote") }

            val coveredSpace = rows().apply { getJSONObject(1).put("end", 13) }
            assertThrows(IOException::class.java) { DiagramTextGeometry.read(geometry(clusters = coveredSpace).put(key, proof(12)), request, usecaseVector, true) }
            assertThrows(IOException::class.java) { DiagramTextGeometry.read(geometry(clusters = rows(.35)).put(key, proof(12)), request, usecaseVector, true) }
            assertThrows(IOException::class.java) { DiagramTextGeometry.read(geometry(clusters = rows(.4)).put(key, proof(12)), request, usecaseVector, true) }
            val anotherGap = rows().put(diagramCluster(18, 22, .2, .7, .4, .8))
            assertThrows(IOException::class.java) { DiagramTextGeometry.read(geometry("$text more", anotherGap).put(key, proof(12)), request, usecaseVector, true) }

            val baseline = DiagramTextGeometry.read(geometry("🔷", JSONArray().put(diagramCluster(0, 2))))
            fun conditional() = JSONObject().put("version", 1).put("sourceSha256", sourceHash)
                .put("geometry", wrapped).put("minVectorGap", 5.0).put("checks", JSONArray().put(
                    JSONObject().put("owner", "usecase-usecase-note-0").put("bounds", JSONArray(listOf(.1, .1, .2, .2)))))
            val family = DiagramTextGeometry.ViewportFamily.USECASE
            assertSame(baseline, baseline.withNodeViewport(conditional(), request, family, usecaseVector, false))
            assertSame(baseline, baseline.withNodeViewport(conditional(), request, family, usecaseVector))
            val candidate = baseline.withNodeViewport(conditional(), request, family, usecaseVector, true)
            assertEquals(text, candidate.classViewport?.geometry?.pageText?.text)
            val wrongFamily = conditional().apply {
                put("geometry", geometry().put(key, classProof()))
                getJSONArray("checks").getJSONObject(0).put("owner", "merman-classId-Actor-0")
            }
            assertSame(baseline, baseline.withNodeViewport(wrongFamily, classRequest,
                DiagramTextGeometry.ViewportFamily.CLASS, usecaseVector, true))
        }
    }

    @Test fun integralSelectionUsesThePaintedViewportForRasterAndWholeFenceCopy() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val article = context.assets.open("examples/text/integral-and-series.tex").bufferedReader().use { it.readText() }
        val document = app.smallthingz.alldoc.core.TexSource.document(article, false, true) { false }
        val flow = requireNotNull(document.markdown)
        val display = flow.diagrams().first()
        val expression = display.renderSource
        val signal = CancellationSignal()
        NativeDiagramWorkerBinding.renderMath(context, expression, signal).use { normal ->
            NativeDiagramWorkerBinding.renderMath(context, expression, signal, DiagramSelectionMode.SELECTION).use { selected ->
                val plain = normal.raster(358, signal)
                try {
                    val raster = selected.rasterWithLabels(358, signal)
                    try {
                        assertTrue(plain.sameAs(raster.bitmap))
                        val mounted = requireNotNull(raster.labels)
                        val whole = requireNotNull(selected.labelsForMarkdownCopy(358, true, signal))
                        assertEquals(10, mounted.glyphs.size)
                        assertEquals(mounted.glyphs, whole.glyphs)
                        assertTrue(mounted.complete && whole.complete)
                        val first = MarkdownRangePoint(article.indexOf("interval."))
                        val last = MarkdownRangePoint(article.indexOf("This sum") + 4)
                        for ((a, b) in listOf(first to last, last to first)) {
                            assertEquals("interval.\n\n∫_0^1 x^2 dx=1/3\n\nThis",
                                renderedMarkdownCopy(flow.plainText, flow.diagrams(), a, b, {
                                    MarkdownRangeLabels(whole.text, whole.complete, whole.mathStructure)
                                }, 128))
                        }
                    } finally { raster.bitmap.recycle() }
                } finally { plain.recycle() }
            }
        }
    }

    @Test fun selectedMathCopiesOnlyPaintedAtomsAndPreservesTheirStructureAcrossOccurrences() {
        val request = DiagramLayoutRequest("\\frac{x+y}{2}", "math", 100L, null, DiagramSelectionMode.SELECTION)
        fun fraction(start: Int, split: Int, end: Int) = JSONObject().put("kind", "fraction")
            .put("start", start).put("split", split).put("end", end)
        fun script(kind: String, start: Int, base: Int, lower: Int, end: Int) = JSONObject().put("kind", kind)
            .put("start", start).put("baseEnd", base).put("lowerEnd", lower).put("end", end)
        fun wire(text: String, vararg groups: JSONObject): JSONObject {
            val rows = JSONArray()
            text.indices.forEach { i -> rows.put(diagramCluster(i, i + 1, i * .04, .1, i * .04 + .03, .2)) }
            return diagramGeometryWire(text, rows).put("order", "MATH_ORDER").put("mathGroups", JSONArray(groups.toList())).put("mathBreaks", JSONArray())
        }
        fun page(value: JSONObject) = requireNotNull(DiagramTextGeometry.read(value, request).pageText)
        val value = wire("x+y2", fraction(0, 3, 4))
        val rendered = page(value)
        assertEquals("+", nativePageWordSelection(0, rendered, PointF(.05f, .15f))?.text)
        assertNull(nativePageWordSelection(0, rendered, PointF(.05f, .24f)))
        for ((first, last) in listOf(0f to .15f, .15f to 0f)) {
            assertEquals("(x+y)/2", nativePageRangeSelection(0, rendered, PointF(first, .15f), PointF(last, .15f))?.text)
        }
        fun copy(p: PageText, start: Int = 0, end: Int = p.text.length) = requireNotNull(p.mathStructure).copy(p.text, start, end)
        fun radical(start: Int, end: Int) = JSONObject().put("kind", "radical").put("start", start)
            .put("split", start + 1).put("end", end)
        val root = page(wire("√x", radical(0, 2)))
        assertEquals("√x", copy(root))
        assertEquals("√", copy(root, 0, 1))
        assertEquals("x", copy(root, 1, 2))
        assertEquals("√(x+y)", copy(page(wire("√x+y", radical(0, 4)))))
        val aligned = page(wire("x=12y=2", fraction(2, 3, 4)).put("mathRows", JSONArray().put(4)))
        assertEquals("x=1/2\ny=2", copy(aligned))
        assertEquals("2\ny", copy(aligned, 3, 5))
        assertEquals("y=2", copy(aligned, 4, 7))
        assertEquals("a=b+c\n=d", copy(page(wire("a=b+c=d").put("mathRows", JSONArray().put(5)))))
        assertThrows(IOException::class.java) { page(wire("rx", radical(0, 2))) }
        assertThrows(IOException::class.java) { page(wire("√x", radical(0, 2)).put("mathRows", JSONArray().put(1))) }
        assertThrows(IOException::class.java) { page(wire("12").put("mathRows", JSONArray().put(1)).put("mathBreaks", JSONArray().put(1))) }
        val spaced = page(wire("12").put("mathBreaks", JSONArray().put(1)))
        assertEquals("1 2", copy(spaced))
        assertEquals("2", copy(spaced, 1, 2))
        assertThrows(IOException::class.java) { page(wire("12").put("mathBreaks", JSONArray().put(2))) }
        assertEquals("x+y", copy(rendered, 0, 3))
        assertEquals("2", copy(rendered, 3, 4))
        assertEquals("(+y)/2", copy(rendered, 1, 4))
        assertEquals("(a/b)/c", copy(page(wire("abc", fraction(0, 2, 3), fraction(0, 1, 2)))))
        assertEquals("a/(b/c)", copy(page(wire("abc", fraction(0, 1, 3), fraction(1, 2, 3)))))
        assertEquals("(a/b) z", copy(page(wire("abz", fraction(0, 1, 2)))))
        assertEquals("(1/2) (3/4)", copy(page(wire("1234", fraction(0, 1, 2), fraction(2, 3, 4)))))
        assertEquals("(a/b)^2", copy(page(wire("ab2", fraction(0, 1, 2), script("scripts", 0, 2, 2, 3)))))
        assertEquals("x^(a/b)", copy(page(wire("xab", fraction(1, 2, 3), script("scripts", 0, 1, 1, 3)))))
        assertEquals("x^2 3", copy(page(wire("x23", script("scripts", 0, 1, 1, 2)))))
        assertEquals("∫_0^1 x^2 dx=1/3", copy(page(wire("∫01x2dx=13", script("limits", 0, 1, 2, 3),
            script("scripts", 3, 4, 4, 5), fraction(8, 9, 10)))))
        val series = page(wire("∑n=1∞14n=13", script("limits", 0, 1, 4, 5), fraction(5, 6, 8),
            script("scripts", 6, 7, 7, 8), fraction(9, 10, 11)))
        assertEquals("∑_(n=1)^∞ (1/(4^n))=1/3", copy(series))
        assertEquals("n=1", copy(series, 1, 4))
        assertThrows(IOException::class.java) { page(wire("abcd", fraction(0, 2, 3), fraction(1, 2, 4))) }
        assertThrows(IOException::class.java) { DiagramTextGeometry.read(value, request.copy(engine = "dot")) }
        assertThrows(IOException::class.java) { DiagramTextGeometry.read(value, request.copy(selectionMode = DiagramSelectionMode.NONE)) }
        val fence = "```math\n${request.source}\n```"
        val flow = app.smallthingz.alldoc.core.MarkdownDocument.parse("$fence\n\nMiddle\n\n$fence")
        val diagrams = flow.diagrams()
        val first = MarkdownRangePoint(diagrams.first().start, 3)
        val last = MarkdownRangePoint(diagrams.last().start, 4)
        for ((a, b) in listOf(first to last, last to first)) {
            assertEquals("2\n\nMiddle\n\n(x+y)/2", renderedMarkdownCopy(flow.plainText, diagrams, a, b,
                { MarkdownRangeLabels(rendered.text, rendered.complete, rendered.mathStructure) }, 100))
        }
    }

    @Test fun retainedKanbanSelectsWholeColumnsInBothDirectionsAtTheRenderedWidth() {
        val assets = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().context.assets
        fun asset(name: String) = assets.open("kanban-basic/$name").bufferedReader().use { it.readText() }
        val meta = JSONObject(asset("result.json"))
        val signal = CancellationSignal()
        capturedPlan {}.use { plan ->
            val request = DiagramLayoutRequest(asset("input.mmd"), "mermaid", 100L, plan, DiagramSelectionMode.SELECTION)
            val geometry = DiagramTextGeometry.read(meta.getJSONObject("textGeometry"), request)
                .withViewportClip(meta.getJSONObject("kanbanViewportSelection"))
            DiagramGraphic(asset("layout.svg"), 425f, 99f, textGeometry = geometry).use { graphic ->
                assertNull(graphic.labelsForViewport(328, signal))
                val expected = "Todo\nitem1\nDoing\nitem2"
                assertEquals(expected, graphic.labelsForViewport(1024, signal)?.text)
                val raster = graphic.rasterWithLabels(328, signal)
                try {
                    val page = requireNotNull(raster.labels)
                    assertTrue(page.complete)
                    val first = page.glyphs.first()
                    val last = page.glyphs.last()
                    val a = PointF(first.left, (first.top + first.bottom) / 2)
                    val b = PointF(last.right, (last.top + last.bottom) / 2)
                    for ((start, end) in listOf(a to b, b to a)) {
                        assertEquals(expected, nativePageRangeSelection(0, page, start, end)?.text)
                    }
                } finally { raster.bitmap.recycle() }
                assertEquals(expected, graphic.labelsForMarkdownCopy(328, true, signal)?.text)
                assertNull(graphic.labelsForMarkdownCopy(128, true, signal))
            }
        }
    }

    @Test fun retainedGanttCopyCrossesTaskAndMeasuredAxisTicks() {
        val assets = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().context.assets
        fun asset(name: String) = assets.open("gantt-basic/$name").bufferedReader().use { it.readText() }
        val meta = JSONObject(asset("result.json"))
        val ticks = "2024-01-01\n03:00\n06:00\n09:00\n12:00\n15:00\n18:00\n21:00\n2024-01-02"
        val expected = "A Gantt Diagram\nA\nTask1\n$ticks"
        capturedPlan {}.use { plan ->
            val request = DiagramLayoutRequest(asset("input.mmd"), "mermaid", 100L, plan, DiagramSelectionMode.SELECTION)
            val geometry = DiagramTextGeometry.read(meta.getJSONObject("textGeometry"), request)
            val signal = CancellationSignal()
            DiagramGraphic(asset("layout.svg"), meta.getDouble("width").toFloat(), meta.getDouble("height").toFloat(),
                textGeometry = geometry).use { diagram ->
                assertNull(diagram.pageText)
                assertNull(diagram.labelsForMarkdownCopy(316, true, signal))
                val page = requireNotNull(diagram.labelsForMarkdownCopy(800, true, signal))
                assertTrue(page.complete)
                assertEquals(expected, page.text)
                val task = page.glyphs.first { it.start == expected.indexOf("Task1") }
                val lastTick = page.glyphs.last()
                val a = PointF(task.left, (task.top + task.bottom) / 2)
                val b = PointF(lastTick.right, (lastTick.top + lastTick.bottom) / 2)
                for ((start, end) in listOf(a to b, b to a)) {
                    assertEquals("Task1\n$ticks", nativePageRangeSelection(0, page, start, end)?.text)
                }
            }
        }
    }

    @Test fun ganttRangesKeepRepeatedTickOccurrencesInAxisOrder() {
        val labels = listOf("Plan", "A", "Task", "Jan 1", "Jan 1", "Jan 2")
        val positions = listOf(.45 to .05, .05 to .35, .5 to .35, .1 to .8, .4 to .8, .7 to .8)
        val rows = JSONArray()
        var cursor = 0
        for ((i, label) in labels.withIndex()) {
            val (x, y) = positions[i]
            label.indices.forEach { j -> rows.put(diagramCluster(cursor+j, cursor+j+1, x+j*.02, y, x+(j+1)*.02, y+.05)) }
            cursor += label.length + 1
        }
        val text = labels.joinToString("\n")
        val wire = diagramGeometryWire(text, rows).put("order", "GANTT_ORDER").put("minVectorGap", 3)
        capturedPlan {}.use { plan ->
            val request = DiagramLayoutRequest("  gantt\r\n title Plan", "mermaid", 100L, plan, DiagramSelectionMode.SELECTION)
            val geometry = DiagramTextGeometry.read(wire, request)
            DiagramGraphic(fixture("-10 20 400 200").svg, 400f, 200f, textGeometry = geometry).use { diagram ->
                val signal = CancellationSignal()
                assertNull(diagram.pageText)
                assertNull(diagram.labelsForMarkdownCopy(250, true, signal))
                val page = requireNotNull(diagram.labelsForMarkdownCopy(400, true, signal))
                assertEquals(text, page.text)
                val first = PointF(.5f, .375f)
                val secondTickEnd = PointF(.5f, .825f)
                for ((a,b) in listOf(first to secondTickEnd, secondTickEnd to first)) assertEquals("Task\nJan 1\nJan 1",
                    nativePageRangeSelection(0, page, a, b)?.text)
            }
            for (other in listOf(request.copy(source = "Gantt"), request.copy(source = "gantt chart"),
                request.copy(source = request.source + "\n%%{init:{}}%%"), request.copy(selectionMode = DiagramSelectionMode.NONE),
                request.copy(engine = "dot"), request.copy(fontPlan = null))) {
                assertThrows(IOException::class.java) { DiagramTextGeometry.read(wire, other) }
            }
        }
    }

    @Test fun retainedPieSelectsAcrossTheLastWedgeAndContiguousRightLegend() {
        val assets = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().context.assets
        fun asset(name: String) = assets.open("pie-pets/$name").bufferedReader().use { it.readText() }
        val meta = JSONObject(asset("result.json"))
        val signal = CancellationSignal()
        capturedPlan {}.use { plan ->
            val request = DiagramLayoutRequest(asset("input.mmd"), "mermaid", 100L, plan, DiagramSelectionMode.SELECTION)
            val measured = DiagramTextGeometry.read(meta.getJSONObject("textGeometry"), request)
            DiagramGraphic(asset("layout.svg"), meta.getDouble("width").toFloat(), meta.getDouble("height").toFloat(),
                textGeometry = measured).use { diagram ->
                val expected = "Pets adopted by volunteers\n79%\n17%\n3%\nDogs\nCats\nRats"
                assertNull(diagram.pageText)
                assertNull(diagram.labelsForMarkdownCopy(450, true, signal))
                val page = requireNotNull(diagram.labelsForMarkdownCopy(552, true, signal))
                assertTrue(page.complete)
                assertEquals(expected, page.text)
                for (range in listOf("3%\nDogs", "Dogs\nCats\nRats", expected)) {
                    val from = expected.indexOf(range)
                    val first = page.glyphs.first { it.start == from }
                    val last = page.glyphs.last { it.end == from+range.length }
                    val a = PointF(first.left, (first.top+first.bottom)/2)
                    val b = PointF(last.right, (last.top+last.bottom)/2)
                    for ((start, end) in listOf(a to b, b to a)) assertEquals(range,
                        nativePageRangeSelection(0, page, start, end)?.text)
                }
            }
        }
    }

    @Test fun pieRangesKeepTheWedgesAndLegendInTheirOwnReadingOrder() {
        // Two equally large wedges have the same painted percentage at different positions.
        val labels = listOf("Pets", "50%", "50%", "Cats", "Dogs")
        val positions = listOf(.1 to .05, .6 to .4, .2 to .4, .8 to .2, .8 to .6)
        val rows = JSONArray()
        var start = 0
        for ((i, label) in labels.withIndex()) {
            val (x, y) = positions[i]
            for (j in label.indices) rows.put(diagramCluster(start+j, start+j+1, x+j*.02, y, x+(j+1)*.02, y+.07))
            start += label.length + 1
        }
        val text = labels.joinToString("\n")
        val wire = diagramGeometryWire(text, rows).put("order", "PIE_ORDER").put("minVectorGap", 4)
        capturedPlan {}.use { plan ->
            val request = DiagramLayoutRequest("%% comment\nPIE\ntitle Pets\n\"Cats\":1\n\"Dogs\":1", "mermaid", 100L,
                plan, DiagramSelectionMode.SELECTION)
            val geometry = DiagramTextGeometry.read(wire, request)
            DiagramGraphic(fixture("-10 20 400 200").svg, 400f, 200f, textGeometry = geometry).use { diagram ->
                assertNull(diagram.pageText)
                val signal = CancellationSignal()
                assertNull(diagram.labelsForViewport(200, signal))
                val page = requireNotNull(diagram.labelsForViewport(400, signal))
                fun expect(a: PointF, b: PointF, value: String) {
                    for ((s, e) in listOf(a to b, b to a)) assertEquals(value, nativePageRangeSelection(0, page, s, e)?.text)
                }
                expect(PointF(.1f,.08f), PointF(.88f,.63f), text)
                expect(PointF(.8f,.23f), PointF(.88f,.63f), "Cats\nDogs")
                expect(PointF(.64f,.43f), PointF(.26f,.43f), "%\n50%")
                expect(PointF(.2f,.43f), PointF(.88f,.23f), "50%\nCats")
                assertEquals(text, diagram.labelsForMarkdownCopy(400, true, signal)?.text)
                assertNull(diagram.labelsForMarkdownCopy(200, true, signal))
            }
            for (other in listOf(request.copy(source = "piechart title Pets"), request.copy(source = "%%{init:{}}%%\npie"),
                request.copy(selectionMode = DiagramSelectionMode.NONE), request.copy(engine = "dot"), request.copy(fontPlan = null)))
                assertThrows(IOException::class.java) { DiagramTextGeometry.read(wire, other) }
            assertThrows(IOException::class.java) { DiagramTextGeometry.read(JSONObject(wire.toString()).apply { remove("minVectorGap") }, request) }
        }
    }

    @Test fun configuredFlowRequiresItsSourceRootFontPlanAndFittedGap() {
        val style = "<style>.box{fill:#123456}</style>"
        val svg = """<svg height="61" id="merman" width="552" xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" class="flowchart" style="max-width:552px" viewBox="4 4 552 61" role="graphics-document document" aria-roledescription="flowchart-v2">$style<g class="node"><rect class="box" x="20" y="20" width="80" height="25"/></g></svg>"""
        val source = "%%{init: {'theme':'dark'}}%%\nflowchart LR\n A-->B"
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(source.toByteArray(Charsets.UTF_8)).toHexString()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dir = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "configured-flow-").toFile()
        try { capturedPlan {}.use { plan ->
            val request = DiagramLayoutRequest(source, "mermaid", 100L, plan, DiagramSelectionMode.SELECTION)
            val view = JSONArray(listOf(4, 4, 552, 61))
            val wire = diagramGeometryWire("A\nB", JSONArray().put(diagramCluster(0, 1)).put(diagramCluster(2, 3, .6, .1, .7, .2)))
                .put("viewBox", view).put("minVectorGap", 2)
            val proof = JSONObject().put("version", 1).put("sourceSha256", digest).put("geometry", wire)
            val base = JSONObject().put("version", 1).put("scope", "RENDERED_LABELS").put("order", "PAINT_ORDER")
                .put("status", "unavailable").put("reasons", JSONArray(listOf("coverage_unverified", "no_supported_visible_labels", "unsupported_label_paint")))
            val meta = JSONObject().put("ok", true).put("width", 552).put("height", 61).put("textGeometry", base)
                .put("semanticGraph", JSONObject().put("version", 1).put("status", "unavailable").put("reason", "label_unavailable"))
                .put("rasterFontsUnused", true).put("fontUsage", JSONObject().put("version", 1).put("scope", "OBSERVED_DIAGRAM_SPANS")
                    .put("generation", plan.generation).put("planFingerprint", plan.fingerprint).put("usedAliases", JSONArray())
                    .put("observations", JSONArray()).put("truncated", false)).put("configuredFlowSelection", proof)
            fun read(owner: DiagramLayoutRequest = request, image: String = svg): DiagramLayoutResult = NativeDiagramOutput.read(0,
                File(dir, "layout.svg").apply { writeText(image) }, File(dir, "result.json").apply { writeText(meta.toString()) }, owner) {}
            val signal = CancellationSignal()
            fun backingSheet(middle: String) = "<style>#merman{fill:#eee}$middle.node rect{fill:#fff}</style>"
            val whiteBacking = backingSheet("")
            val stopped = listOf(backingSheet(".unused{}"), backingSheet(".unused{--unused:1}"))
            val sheets = listOf(style, whiteBacking, "<style>.box{fill:#123456} .broken[</style>",
                "<style>.box{fill:#123456</style>", style + style,
                "<style>@media screen {.box{fill:#123456}}</style>", "") + stopped
            for (sheet in sheets) {
                val result = read(image = svg.replace(style, sheet))
                assertTrue(requireNotNull(result.svg.mathViewport).requiresCompleteCss)
                DiagramGraphic(result.svg, result.width, result.height, textGeometry = result.textGeometry).use { graphic ->
                    assertNull(graphic.pageText)
                    assertNull(graphic.labelsForViewport(552, signal))
                    val expected = if (sheet == style || sheet == whiteBacking) "A\nB" else null
                    assertEquals(expected, graphic.labelsForViewport(1104, signal)?.text)
                    assertEquals(expected, graphic.labelsForMarkdownCopy(1104, true, signal)?.text)
                    val ordinary = graphic.raster(1104, signal)
                    try {
                        val selected = graphic.rasterWithLabels(1104, signal)
                        try {
                            assertTrue(ordinary.sameAs(selected.bitmap))
                            val ink = ordinary.getPixel(60, 50)
                            when (sheet) {
                                in stopped -> assertEquals(android.graphics.Color.rgb(238, 238, 238), ink)
                                whiteBacking -> assertEquals(android.graphics.Color.WHITE, ink)
                                else -> assertTrue(ink != android.graphics.Color.WHITE)
                            }
                            assertEquals(expected, selected.labels?.text)
                        } finally { selected.bitmap.recycle() }
                    } finally { ordinary.recycle() }
                }
            }
            fun rejected(result: DiagramLayoutResult) {
                assertEquals(DiagramTextGeometry.Status.UNAVAILABLE, result.textGeometry?.status)
                assertNull(result.svg.mathViewport)
            }
            val partial = diagramGeometryWire("A").put("viewBox", view).put("status", "partial")
                .put("reasons", JSONArray().put("coverage_unverified"))
            meta.put("textGeometry", partial)
            val retained = read()
            assertNull(retained.svg.mathViewport)
            DiagramGraphic(retained.svg, retained.width, retained.height, textGeometry = retained.textGeometry).use { graphic ->
                for (width in listOf(552, 1104)) {
                    val page = requireNotNull(graphic.labelsForViewport(width, signal))
                    assertEquals("A", page.text)
                    assertFalse(page.complete)
                }
            }
            meta.put("textGeometry", JSONObject(base.toString()).put("reasons", JSONArray().put("limit_exceeded")))
            rejected(read())
            meta.put("textGeometry", base)
            rejected(read(request.copy(source = source + "\n")))
            rejected(read(image = svg.replace("flowchart-v2", "other")))
            view.put(2, Math.nextUp(552.0))
            rejected(read())
            view.put(2, 552)
            val usage = meta.getJSONObject("fontUsage")
            val wrong = (if (plan.fingerprint.first() == 'a') "b" else "a") + plan.fingerprint.drop(1)
            usage.put("planFingerprint", wrong)
            rejected(read())
            usage.put("planFingerprint", plan.fingerprint)
            meta.put("rasterFontsUnused", false)
            rejected(read())
            meta.remove("textGeometry")
            assertThrows(IOException::class.java) { read(request.copy(selectionMode = DiagramSelectionMode.NONE)) }
        } } finally { dir.deleteRecursively() }
    }

    @Test fun configuredMindmapGeometryBelongsToItsExactSourceAndRenderedWidth() {
        val assets = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().context.assets
        fun asset(name: String) = assets.open("mindmap-configured-dark/$name").bufferedReader().use { it.readText() }
        val meta = JSONObject(asset("result.json"))
        val wire = meta.getJSONObject("textGeometry")
        val signal = CancellationSignal()
        capturedPlan {}.use { plan ->
            val request = DiagramLayoutRequest(asset("input.mmd"), "mermaid", 100L, plan, DiagramSelectionMode.SELECTION)
            assertThrows(IOException::class.java) { DiagramTextGeometry.read(wire, request.copy(source = request.source + "\n")) }
            val measured = DiagramTextGeometry.read(wire, request).withViewportClip(meta.getJSONObject("mindmapViewportSelection"), mindmap = true)
            DiagramGraphic(asset("layout.svg"), meta.getDouble("width").toFloat(), meta.getDouble("height").toFloat(),
                textGeometry = measured).use { diagram ->
                assertNull(diagram.pageText)
                assertNull(diagram.labelsForViewport(720, signal))
                val page = requireNotNull(diagram.labelsForMarkdownCopy(720, true, signal))
                assertTrue(page.complete)
                assertEquals("Root\nOrigins\nLong history\nPopularisation\nResearch\nOnboarding\nMethods\nDevelopment\nProducts\nPractices\nCommunity", page.text)
                val first = page.glyphs.first { it.start == page.text.indexOf("Origins") }
                val last = page.glyphs.last { it.end == page.text.indexOf("Development")-1 }
                val a = PointF(first.left, (first.top+first.bottom)/2)
                val b = PointF(last.right, (last.top+last.bottom)/2)
                for ((start, end) in listOf(a to b, b to a)) assertEquals("Origins\nLong history\nPopularisation\nResearch\nOnboarding\nMethods",
                    nativePageRangeSelection(0, page, start, end)?.text)
            }
        }
    }

    @Test fun retainedMindmapCopyIncludesEachMeasuredBranchInPreorder() {
        val assets = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().context.assets
        fun asset(name: String) = assets.open("mindmap-classic/$name").bufferedReader().use { it.readText() }
        val input = asset("input.mmd")
        val meta = JSONObject(asset("result.json"))
        val expected = "Root\nOrigins\nLong history\nPopularisation\nResearch\nOnboarding\nMethods\nDevelopment\nProducts\nPractices\nCommunity"
        capturedPlan {}.use { plan ->
            val request = DiagramLayoutRequest(input, "mermaid", 100L, plan, DiagramSelectionMode.SELECTION)
            val geometry = DiagramTextGeometry.read(meta.getJSONObject("textGeometry"), request)
                .withViewportClip(meta.getJSONObject("mindmapViewportSelection"), mindmap = true)
            val signal = CancellationSignal()
            DiagramGraphic(asset("layout.svg"), meta.getDouble("width").toFloat(), meta.getDouble("height").toFloat(),
                textGeometry = geometry).use { diagram ->
                assertNull(diagram.pageText)
                assertNull(diagram.labelsForViewport(720, signal))
                assertNull(diagram.labelsForMarkdownCopy(128, true, signal))
                val page = requireNotNull(diagram.labelsForMarkdownCopy(720, true, signal))
                assertEquals(expected, page.text)
                assertTrue(page.complete)
                assertEquals(expected, diagram.labelsForViewport(2048, signal)?.text)
                val first = page.glyphs.first { it.start == expected.indexOf("Methods") }
                val last = page.glyphs.last()
                val a = PointF(first.left, (first.top + first.bottom) / 2)
                val b = PointF(last.right, (last.top + last.bottom) / 2)
                for ((start, end) in listOf(a to b, b to a)) {
                    assertEquals(expected.substringAfter("Onboarding\n"), nativePageRangeSelection(0, page, start, end)?.text)
                }
            }
        }
    }

    @Test fun dotWholeFenceUsesTheSelectedVectorAtTheActualFit() {
        val svg = """<svg xmlns="http://www.w3.org/2000/svg" width="100" height="100" viewBox="0 0 100 100"/>"""
        val vector = DiagramSvgPayload.fromString(svg)
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(svg.toByteArray()).toHexString()
        val proof = JSONObject().put("version", 1).put("svgSha256", hash).put("minVectorGap", 1)
        val rows = JSONArray().put(diagramCluster(0, 1)).put(diagramCluster(2, 3, .1, .6, .3, .8))
        val wire = diagramGeometryWire("A\nA", rows).put("viewBox", JSONArray(listOf(0, 0, 100, 100)))
            .put("status", "partial").put("reasons", JSONArray().put("coverage_unverified"))
        capturedPlan {}.use { plan ->
            val request = DiagramLayoutRequest("digraph { a -> b }", "dot", 100L, plan, DiagramSelectionMode.SELECTION)
            val usage = DiagramFontUsage(plan.generation, plan.fingerprint, emptySet(), "{}")
            val baseline = DiagramTextGeometry.read(wire, request)
            assertSame(baseline, baseline.withDotCompleteViewport(proof, request.copy(engine = "mermaid"), usage, vector))
            assertSame(baseline, baseline.withDotCompleteViewport(proof, request, usage, DiagramSvgPayload.fromString(svg + " ")))
            assertSame(baseline, baseline.withDotCompleteViewport(proof, request, null, vector))
            val geometry = baseline.withDotCompleteViewport(proof, request, usage, vector)
            DiagramGraphic(svg, 100f, 100f, textGeometry = geometry).use { graphic ->
                val signal = CancellationSignal()
                for ((width, complete) in listOf(100 to false, 300 to true)) {
                    val page = requireNotNull(graphic.labelsForMarkdownCopy(width, true, signal))
                    assertEquals("A\nA", page.text)
                    assertEquals(complete, page.complete)
                    assertEquals(page, graphic.labelsForViewport(width, signal))
                    val raster = graphic.rasterWithLabels(width, signal)
                    try { assertEquals(page, raster.labels) } finally { raster.bitmap.recycle() }
                }
            }
        }
    }

    @Test fun mindmapRootCopyRequiresItsScaleQualifiedViewport() {
        val wire = diagramGeometryWire("root", JSONArray().put(diagramCluster(0, 4, .2, .2, .6, .8)))
            .put("viewBox", JSONArray().put(0).put(0).put(100).put(40)).put("minVectorGap", 1.0)
        capturedPlan {}.use { plan ->
            val request = DiagramLayoutRequest("mindmap\n  root", "mermaid", 100L, plan, DiagramSelectionMode.SELECTION)
            val geometry = DiagramTextGeometry.read(wire, request)
            assertThrows(IOException::class.java) { DiagramTextGeometry.read(JSONObject(wire.toString()).apply { remove("minVectorGap") }, request) }
            assertThrows(IOException::class.java) { DiagramTextGeometry.read(wire, request.copy(source = "classDiagram")) }
            val svg = """<svg xmlns="http://www.w3.org/2000/svg" width="100" height="40" viewBox="0 0 100 40"/>"""
            DiagramGraphic(svg, 100f, 40f, textGeometry = geometry).use { graphic ->
                val signal = CancellationSignal()
                assertNull(graphic.pageText)
                assertNull(graphic.labelsForMarkdownCopy(200, true, signal))
                assertEquals("root", graphic.labelsForMarkdownCopy(250, true, signal)?.text)
            }
        }
    }

    @Test fun kanbanTightLabelRequiresTheLiveRectangularClipOfItsOwnUse() {
        val text = "Board"
        val wire = diagramGeometryWire(text, JSONArray().put(diagramCluster(0, 5, .12, .2, .25, .4)))
            .put("viewBox", JSONArray().put(0).put(0).put(100).put(40))
            .put("order", "KANBAN_ORDER").put("minVectorGap", .5)
        for (mindmap in listOf(false, true)) {
        val prefix = if (mindmap) "mindmap" else "merman"
        val owner = "$prefix-foreignobject-label-0"
        wire.put("order", if (mindmap) "PAINT_ORDER" else "KANBAN_ORDER")
        val check = JSONObject().put("owner", owner).put("origin", JSONArray().put(.1).put(.1))
            .put("bounds", JSONArray().put(.12).put(.2).put(.25).put(.4))
        val proof = JSONObject().put("version", 1).put("minVectorGap", 5).put("checks", JSONArray().put(check))
        capturedPlan {}.use { plan ->
            val source = if (mindmap) "mindmap\n  Board" else "kanban\n  Board"
            val request = DiagramLayoutRequest(source, "mermaid", 100L, plan, DiagramSelectionMode.SELECTION)
            val base = DiagramTextGeometry.read(wire, request)
            val candidate = base.withViewportClip(proof, mindmap)
            val signal = CancellationSignal()
            fun verify(id: String = owner, x: Int = 10, window: Int = 24, repeatUse: Boolean = false, hole: Boolean = false, expected: String?) {
                val instance = """<use href="#$id" transform="translate($x 4)"/>"""
                val svg = """<svg xmlns="http://www.w3.org/2000/svg" width="100" height="40" viewBox="0 0 100 40">
                    <defs><g id="$id"><svg width="$window" height="18" overflow="hidden">
                    <rect x="2" y="4" width="13" height="8" fill="#333"/></svg></g></defs>
                    <defs><clipPath id="sides"><rect width="16" height="40"/><rect x="20" width="80" height="40"/></clipPath></defs>
                    <g ${if (hole) "clip-path=\"url(#sides)\"" else ""}>$instance${if (repeatUse) instance else ""}</g></svg>"""
                DiagramGraphic(svg, 100f, 40f, textGeometry = candidate).use { diagram ->
                    assertNull(diagram.labelsForViewport(100, signal))
                    val ordinary = diagram.raster(100, signal)
                    try {
                        val raster = diagram.rasterWithLabels(100, signal)
                        try {
                            assertEquals(expected, raster.labels?.text)
                            assertTrue(ordinary.sameAs(raster.bitmap))
                        } finally { raster.bitmap.recycle() }
                    } finally { ordinary.recycle() }
                    assertEquals(expected, diagram.labelsForMarkdownCopy(100, true, signal)?.text)
                    assertNull(diagram.labelsForMarkdownCopy(20, true, signal))
                }
            }
            verify(expected = text)
            verify(id = "$prefix-foreignobject-label-1", expected = null)
            verify(x = 11, expected = null)
            verify(window = 14, expected = null)
            verify(repeatUse = true, expected = null)
            verify(hole = true, expected = null)
        }
        }
    }

    @Test fun kanbanRangesFollowColumnMembershipWithRepeatedCardCaptions() {
        val text = "Todo\nCard\nEmpty\nDoing\nCard"
        val rows = JSONArray().put(diagramCluster(0, 4, .1, .1, .22, .2))
            .put(diagramCluster(5, 9, .1, .5, .22, .6))
            .put(diagramCluster(10, 15, .4, .1, .52, .2))
            .put(diagramCluster(16, 21, .7, .1, .82, .2))
            .put(diagramCluster(22, 26, .7, .5, .82, .6))
        val wire = diagramGeometryWire(text, rows).put("order", "KANBAN_ORDER").put("minVectorGap", 4.0)
        capturedPlan {}.use { plan ->
            val request = DiagramLayoutRequest("kanban\n  Todo\n    a[Card]\n  Empty\n  Doing\n    b[Card]",
                "mermaid", 100L, plan, DiagramSelectionMode.SELECTION)
            val geometry = DiagramTextGeometry.read(wire, request)
            val svg = SVG.getFromString("""<svg xmlns="http://www.w3.org/2000/svg" viewBox="-10 20 400 200"/>""")
            assertNull(diagramLabelsForRaster(svg, geometry, 200, 100))
            val page = requireNotNull(diagramLabelsForRaster(svg, geometry, 400, 200))
            assertThrows(IOException::class.java) {
                DiagramTextGeometry.read(JSONObject(wire.toString()).apply { remove("minVectorGap") }, request)
            }
            val first = PointF(.1f, .55f)
            val last = PointF(.82f, .55f)
            for ((a, b) in listOf(first to last, last to first)) {
                assertEquals("Card\nEmpty\nDoing\nCard", nativePageRangeSelection(0, page, a, b)?.text)
            }
            for (other in listOf(request.copy(source = "kanbanExtra"), request.copy(source = "sequenceDiagram"),
                request.copy(source = request.source + "\n%%{init: {}}%%"), request.copy(engine = "dot"),
                request.copy(fontPlan = null), request.copy(selectionMode = DiagramSelectionMode.NONE))) {
                assertThrows(IOException::class.java) { DiagramTextGeometry.read(wire, other) }
            }
        }
    }

    @Test fun selectedPlainSequencePublishesOrderedOccurrencesAndRejectsUnrelatedOwners() {
        val labels = listOf("top", "bottom", "B", "line one", "line two", "top", "bottom", "B")
        val rows = JSONArray()
        var offset = 0
        val positions = listOf(.1 to .1, .1 to .2, .7 to .1, .4 to .4, .4 to .5, .1 to .75, .1 to .85, .7 to .75)
        for ((index, label) in labels.withIndex()) {
            val (left, top) = positions[index]
            rows.put(diagramCluster(offset, offset + label.length, left, top, left + .15, top + .05))
            offset += label.length + 1
        }
        val wire = diagramGeometryWire(labels.joinToString("\n"), rows).put("order", "SEQUENCE_ORDER")
            .put("status", "partial").put("reasons", JSONArray().put("coverage_unverified"))
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dir = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "sequence-order-").toFile()
        try { capturedPlan {}.use { plan ->
            val request = DiagramLayoutRequest("  sequenceDiagram\r\nA->>B: line one<br/>line two", "mermaid", 100L,
                plan, DiagramSelectionMode.SELECTION)
            val svg = File(dir, "layout.svg").also { it.writeText(fixture().svg) }
            val metadata = File(dir, "result.json").also {
                it.writeText(JSONObject().put("ok", true).put("width", 400).put("height", 200)
                    .put("semanticGraph", JSONObject().put("version", 1).put("status", "unavailable").put("reason", "unsupported_diagram"))
                    .put("textGeometry", wire).toString())
            }
            val result = requireNotNull(NativeDiagramOutput.read(0, svg, metadata, request) {}.textGeometry)
            assertEquals(DiagramTextGeometry.Order.SEQUENCE_ORDER, result.order)
            val page = requireNotNull(result.pageText)
            val first = PointF(.4f, .43f)
            val last = PointF(.55f, .53f)
            for ((a, b) in listOf(first to last, last to first)) {
                val copied = requireNotNull(nativePageRangeSelection(0, page, a, b)).text
                assertEquals("line one\nline two", copied)
                assertEquals(17, copied.toByteArray().size)
            }
            assertEquals("top\nbottom\nB\nline one", nativePageRangeSelection(0, page,
                PointF(.1f, .12f), PointF(.55f, .43f))?.text)
            for (other in listOf(request.copy(source = "flowchart LR\nA-->B"), request.copy(engine = "dot"),
                request.copy(source = "sequenceDiagramExtra"), request.copy(source = request.source + "\n%%{init: {}}%%"),
                request.copy(fontPlan = null), request.copy(selectionMode = DiagramSelectionMode.NONE))) {
                assertThrows(IOException::class.java) { NativeDiagramOutput.read(0, svg, metadata, other) {} }
            }
            assertThrows(IOException::class.java) { DiagramTextGeometry.read(wire) }
        } } finally { dir.deleteRecursively() }
    }

    @Test fun parsedDiagramGeometryKeepsClustersAndSelectsRootLabelsWithoutInventedBridges() {
        // Logical offsets are UTF-16. Only the explicit LF separators lack rectangles.
        val text = "e\u0301\n\uD83D\uDE00\nאב\nab cd\njoin"
        val rows = JSONArray()
            .put(diagramCluster(0, 1, .1, .1, .2, .2))
            .put(diagramCluster(1, 2, .1, .1, .2, .2))
            .put(diagramCluster(3, 5, .3, .1, .4, .2))
            .put(diagramCluster(6, 7, .7, .25, .8, .35, rtl = true))
            .put(diagramCluster(7, 8, .6, .25, .7, .35, rtl = true))
            // One measured footprint crosses a lexical word boundary: no internal caret is evidenced.
            .put(diagramCluster(9, 14, .1, .4, .4, .5))
            .put(diagramCluster(15, 17, .1, .7, .2, .8))
            .put(diagramCluster(17, 19, .6, .7, .7, .8))
        val geometry = DiagramTextGeometry.read(diagramGeometryWire(text, rows))
        val page = requireNotNull(geometry.pageText)
        assertEquals(DiagramTextGeometry.Status.AVAILABLE, geometry.status)
        assertEquals(DiagramTextGeometry.Order.PAINT_ORDER, geometry.order)
        assertEquals(PageTextScope.RENDERED_LABELS, geometry.scope)
        assertEquals(PageTextScope.RENDERED_LABELS, page.scope)
        assertEquals(DiagramTextViewBox(-10f, 20f, 400f, 200f), geometry.viewBox)
        assertTrue(page.complete)
        assertEquals("e\u0301", requireNotNull(nativePageWordSelection(0, page, PointF(.15f, .15f))).text)
        val emoji = requireNotNull(nativePageRangeSelection(0, page, PointF(.3f, .15f), PointF(.4f, .15f)))
        assertEquals("\uD83D\uDE00", emoji.text)
        assertEquals(3, emoji.startOffset)
        assertEquals(5, emoji.endOffset)
        val rtl = requireNotNull(nativePageRangeSelection(0, page, PointF(.8f, .3f), PointF(.6f, .3f)))
        assertEquals("אב", rtl.text)
        assertEquals(6, rtl.startOffset)
        assertEquals(8, rtl.endOffset)
        assertTrue(rtl.startRtl && rtl.endRtl)
        assertEquals(.8f, rtl.start.x, 0f)
        assertEquals(.6f, rtl.end.x, 0f)
        val spanning = requireNotNull(nativePageWordSelection(0, page, PointF(.35f, .45f)))
        assertEquals("ab cd", spanning.text)
        assertEquals(9, spanning.startOffset)
        assertEquals(14, spanning.endOffset)
        assertEquals("ab cd", requireNotNull(nativePageRangeSelection(0, page,
            PointF(.11f, .45f), PointF(.39f, .45f))).text)
        for (point in listOf(PointF(.15f, .75f), PointF(.65f, .75f))) {
            val word = requireNotNull(nativePageWordSelection(0, page, point))
            assertEquals("join", word.text)
            assertEquals(2, word.boxes.size)
            assertTrue(word.boxes.none { .4f in it.left..it.right && .75f in it.top..it.bottom })
        }
        assertNull(nativePageWordSelection(0, page, PointF(.4f, .75f)))
        assertEquals(text, page.text)
        assertNull(nativePageAllSelection(0, page))
        assertTrue(page.selectionBoxes.none { it.approximateCaret })
        assertEquals(1, page.glyphs.count { it.start == 0 && it.end == 2 })

        val ligature = requireNotNull(DiagramTextGeometry.read(diagramGeometryWire("fi", JSONArray()
            .put(diagramCluster(0, 1)).put(diagramCluster(1, 2)))).pageText)
        assertEquals(1, ligature.glyphs.size)
        assertEquals(1, ligature.selectionBoxes.size)
        assertEquals(0, ligature.glyphs.single().start)
        assertEquals(2, ligature.glyphs.single().end)
        assertFalse(ligature.selectionBoxes.single().approximateCaret)
        assertEquals("fi", requireNotNull(nativePageRangeSelection(0, ligature,
            PointF(.11f, .15f), PointF(.29f, .15f))).text)

        // Normalization of a separately measured combining mark creates an equal next footprint.
        // It must be coalesced after grapheme expansion, before PageText could invent caret slots.
        val normalized = requireNotNull(DiagramTextGeometry.read(diagramGeometryWire("a\u0301b", JSONArray()
            .put(diagramCluster(0, 1, .1, .1, .2, .2))
            .put(diagramCluster(1, 2, .2, .1, .3, .2))
            .put(diagramCluster(2, 3, .1, .1, .3, .2)))).pageText)
        assertEquals(1, normalized.glyphs.size)
        assertEquals(0, normalized.glyphs.single().start)
        assertEquals(3, normalized.glyphs.single().end)
        assertEquals(1, normalized.selectionBoxes.size)
        assertFalse(normalized.selectionBoxes.single().approximateCaret)
        val wholeCluster = requireNotNull(nativePageRangeSelection(0, normalized,
            PointF(.11f, .15f), PointF(.29f, .15f)))
        assertEquals("a\u0301b", wholeCluster.text)
        assertEquals(0, wholeCluster.startOffset)
        assertEquals(3, wholeCluster.endOffset)
    }

    @Test fun splitEnclosingMarkAndFollowingWordHaveIndependentHits() {
        val text = "!\u20DDNext"
        val rows = JSONArray()
            .put(diagramCluster(0, 1, .10, .15, .24, .25))
            .put(diagramCluster(1, 2, .06, .10, .27, .30))
            .put(diagramCluster(2, 6, .45, .12, .75, .28))
        val page = requireNotNull(DiagramTextGeometry.read(diagramGeometryWire(text, rows)).pageText)
        assertEquals(listOf(0 to 2, 2 to 6), page.glyphs.map { it.start to it.end })
        for (point in listOf(PointF(.15f, .20f), PointF(.08f, .20f))) {
            val symbol = requireNotNull(nativePageWordSelection(0, page, point))
            assertEquals("!\u20DD", symbol.text)
            assertEquals(0, symbol.startOffset)
            assertEquals(2, symbol.endOffset)
        }
        assertEquals("Next", nativePageWordSelection(0, page, PointF(.60f, .20f))?.text)
        assertNull(nativePageWordSelection(0, page, PointF(.35f, .20f)))
    }

    @Test fun prependSignAndAllDigitsRemainOneWordFromEitherHit() {
        val text = "\u0600123"
        val rows = JSONArray()
            .put(diagramCluster(0, 1, .10, .10, .17, .30))
            .put(diagramCluster(1, 2, .17, .10, .25, .30))
            .put(diagramCluster(2, 4, .25, .10, .50, .30))
        val page = requireNotNull(DiagramTextGeometry.read(diagramGeometryWire(text, rows)).pageText)
        assertEquals(listOf(0 to 2, 2 to 4), page.glyphs.map { it.start to it.end })
        for (x in listOf(.14f, .21f, .40f)) {
            val selected = requireNotNull(nativePageWordSelection(0, page, PointF(x, .20f)))
            assertEquals(text, selected.text)
            assertEquals(0, selected.startOffset)
            assertEquals(text.length, selected.endOffset)
        }
    }

    @Test fun fractionalViewBoxPublishesHitsOnThePaintedRaster() {
        val wire = diagramGeometryWire("A", JSONArray().put(diagramCluster(0, 1, .25, .25, .50, .75)))
            .put("viewBox", JSONArray(listOf(4, 4, 61.2, 60)))
        val geometry = DiagramTextGeometry.read(wire)
        val svg = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="4 4 61.2 60"><rect x="19.3" y="19" width="15.3" height="30"/></svg>"""
        val signal = CancellationSignal()
        DiagramGraphic(svg, 61.2f, 60f, textGeometry = geometry).use { graphic ->
            val raster = graphic.rasterWithLabels(300, signal)
            try {
                val labels = requireNotNull(raster.labels)
                val ink = PointF(.375f, .50f)
                val blank = PointF(.125f, .50f)
                assertEquals(graphic.labelsForViewport(300, signal), labels)
                assertEquals(Color.BLACK, raster.bitmap.getPixel(112, 147))
                assertEquals(Color.WHITE, raster.bitmap.getPixel(37, 147))
                assertEquals("A", nativePageWordSelection(0, labels, ink)?.text)
                assertNull(nativePageWordSelection(0, labels, blank))
            } finally { raster.bitmap.recycle() }
        }
    }

    @Test fun viewportLabelsMatchRastersWithoutReportingARasterPublication() {
        val wire = diagramGeometryWire().put("status", "partial").put("reasons", JSONArray().put("coverage_unverified"))
        val geometry = DiagramTextGeometry.read(wire)
        val signal = CancellationSignal()
        val svg = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="-10 20 400 200"><rect x="0" y="40" width="40" height="30"/></svg>"""
        var publications = 0
        DiagramGraphic(svg, 400f, 201f, onRasterReady = { publications++ }, textGeometry = geometry).use { graphic ->
            val labels = requireNotNull(graphic.labelsForViewport(73, signal))
            assertFalse(labels.complete)
            assertEquals(labels, graphic.labelsForMarkdownCopy(73, true, signal))
            assertEquals(labels, graphic.labelsForMarkdownCopy(73, false, signal))
            assertEquals(0, publications)
            val cancelled = CancellationSignal().apply { cancel() }
            for (mode in ReadingMode.entries) {
                val appearance = ThemeSettings(mode)
                assertThrows(OperationCanceledException::class.java) {
                    graphic.rasterWithLabels(73, cancelled, appearance)
                }
                val raster = graphic.rasterWithLabels(73, signal, appearance)
                try {
                    assertEquals(mode.name, labels, raster.labels)
                    assertEquals(73, raster.bitmap.width)
                    assertEquals(37, raster.bitmap.height)
                    val whole = PageRegion(0f, 0f, 1f, 1f, raster.bitmap.width, raster.bitmap.height)
                    val tile = graphic.rasterRegion(whole, raster.bitmap.width, raster.bitmap.height, signal, appearance)
                    try { assertArrayEquals(mode.name, pixels(raster.bitmap), pixels(tile)) }
                    finally { tile.recycle() }
                } finally { raster.bitmap.recycle() }
                assertEquals(1, publications)
            }
            assertThrows(IOException::class.java) { graphic.labelsForViewport(4097, signal) }
        }
        for (unsupported in listOf(svg.replace("400 200", "401 200"),
                svg.replace("viewBox=", "preserveAspectRatio=\"xMidYMid slice\" viewBox="))) {
            DiagramGraphic(unsupported, 400f, 201f, textGeometry = geometry).use { graphic ->
                assertNull(graphic.labelsForViewport(73, signal))
            }
        }
    }

    @Test fun parsedDiagramStatusOwnsImmutableGeometryAndPartialDisablesSelectAll() {
        val row = diagramCluster(0, 2)
        val rows = JSONArray().put(row)
        val reasons = JSONArray().put("omitted_labels")
        val wire = diagramGeometryWire("ab", rows).put("status", "partial").put("reasons", reasons)
        val parsed = DiagramTextGeometry.read(wire)
        val page = requireNotNull(parsed.pageText)
        assertEquals(DiagramTextGeometry.Status.PARTIAL, parsed.status)
        assertEquals(listOf("omitted_labels"), parsed.reasons)
        assertFalse(page.complete)
        val selected = requireNotNull(nativePageWordSelection(0, page, PointF(.2f, .15f)))
        assertEquals("ab", selected.text)
        assertFalse(selected.canSelectAll)
        assertNull(nativePageAllSelection(0, page))
        val originalBoxes = page.boxes.toList()
        val originalGlyphs = page.glyphs.toList()
        val originalViewBox = parsed.viewBox
        wire.getJSONArray("viewBox").put(0, 700.0).put(2, 1.0)
        row.put("end", 1).put("left", .8)
        rows.put(diagramCluster(1, 2))
        reasons.put("later_mutation")
        wire.put("text", "changed").put("status", "available")
        assertEquals("ab", page.text)
        assertEquals(originalBoxes, page.boxes)
        assertEquals(originalGlyphs, page.glyphs)
        assertEquals(DiagramTextViewBox(-10f, 20f, 400f, 200f), originalViewBox)
        assertEquals(originalViewBox, parsed.viewBox)
        assertEquals(listOf("omitted_labels"), parsed.reasons)
        assertEquals("ab", requireNotNull(nativePageWordSelection(0, page, PointF(.2f, .15f))).text)
        assertThrows(UnsupportedOperationException::class.java) { (parsed.reasons as MutableList<String>).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (page.boxes as MutableList<TextBox>).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (page.glyphs as MutableList<TextBox>).clear() }
        assertTrue(parsed.retainedBytes >= page.text.length * 2L + parsed.reasons.sumOf { it.length * 2L })

        val unavailableWire = JSONObject().put("version", 1).put("status", "unavailable")
            .put("scope", "RENDERED_LABELS").put("order", "PAINT_ORDER")
            .put("reasons", JSONArray().put("unsupported_geometry"))
        val unavailable = DiagramTextGeometry.read(unavailableWire)
        assertEquals(DiagramTextGeometry.Status.UNAVAILABLE, unavailable.status)
        assertNull(unavailable.pageText)
        assertNull(unavailable.viewBox)
        assertEquals(PageTextScope.RENDERED_LABELS, unavailable.scope)
        assertEquals(listOf("unsupported_geometry"), unavailable.reasons)
        assertTrue(unavailable.retainedBytes > 0)
    }

    @Test fun malformedDiagramGeometryRejectsAmbiguousOffsetsStatusAndRectangles() {
        val bad = listOf<Pair<String, (JSONObject) -> Unit>>(
            "missing version" to { it.remove("version") },
            "fractional version" to { it.put("version", 1.0) },
            "unknown status" to { it.put("status", "complete") },
            "wrong scope" to { it.put("scope", "WHOLE_PAGE") },
            "wrong order" to { it.put("order", "READING_ORDER") },
            "missing viewBox" to { it.remove("viewBox") },
            "short viewBox" to { it.put("viewBox", JSONArray().put(0).put(0).put(1)) },
            "extra viewBox dimension" to { it.getJSONArray("viewBox").put(1) },
            "string viewBox dimension" to { it.getJSONArray("viewBox").put(0, "0") },
            "zero viewBox width" to { it.getJSONArray("viewBox").put(2, 0) },
            "negative viewBox height" to { it.getJSONArray("viewBox").put(3, -1) },
            "Float-overflow viewBox" to { it.getJSONArray("viewBox").put(2, Double.MAX_VALUE) },
            "Float-underflow viewBox extent" to { it.getJSONArray("viewBox").put(2, Double.MIN_VALUE) },
            "missing reasons" to { it.remove("reasons") },
            "non-array reasons" to { it.put("reasons", "omitted_labels") },
            "available with reason" to { it.put("reasons", JSONArray().put("omitted_labels")) },
            "partial without reason" to { it.put("status", "partial") },
            "duplicate reasons" to { it.put("status", "partial").put("reasons", JSONArray().put("omitted").put("omitted")) },
            "invalid reason" to { it.put("status", "partial").put("reasons", JSONArray().put("Not a code")) },
            "non-string reason" to { it.put("status", "partial").put("reasons", JSONArray().put(1)) },
            "unavailable with text" to { it.put("status", "unavailable").put("reasons", JSONArray().put("unsupported_geometry")) },
            "unavailable with viewBox only" to {
                it.put("status", "unavailable").put("reasons", JSONArray().put("unsupported_geometry"))
                it.remove("text"); it.remove("clusters")
            },
            "empty text" to { it.put("text", "") },
            "unpaired high surrogate" to { it.put("text", "\uD800b") },
            "unpaired low surrogate" to { it.put("text", "a\uDC00") },
            "empty clusters" to { it.put("clusters", JSONArray()) },
            "non-object cluster" to { it.put("clusters", JSONArray().put(1)) },
            "negative start" to { it.getJSONArray("clusters").getJSONObject(0).put("start", -1) },
            "fractional offset" to { it.getJSONArray("clusters").getJSONObject(0).put("start", .5) },
            "string offset" to { it.getJSONArray("clusters").getJSONObject(0).put("end", "2") },
            "empty range" to { it.getJSONArray("clusters").getJSONObject(0).put("end", 0) },
            "outside text" to { it.getJSONArray("clusters").getJSONObject(0).put("end", 3) },
            "non-boolean direction" to { it.getJSONArray("clusters").getJSONObject(0).put("rtl", 0) },
            "outside rectangle" to { it.getJSONArray("clusters").getJSONObject(0).put("right", 1.01) },
            "empty rectangle" to { it.getJSONArray("clusters").getJSONObject(0).put("right", .1) },
            "inverted rectangle" to { it.getJSONArray("clusters").getJSONObject(0).put("bottom", .05) },
            "non-numeric rectangle" to { it.getJSONArray("clusters").getJSONObject(0).put("top", "NaN") },
            "overlap" to { it.put("clusters", JSONArray().put(diagramCluster(0, 2)).put(diagramCluster(1, 2))) },
            "reversed rows" to { it.put("clusters", JSONArray().put(diagramCluster(1, 2)).put(diagramCluster(0, 1))) },
            "uncovered prefix" to { it.put("clusters", JSONArray().put(diagramCluster(1, 2))) },
            "uncovered suffix" to { it.put("clusters", JSONArray().put(diagramCluster(0, 1))) },
            "uncovered interior space" to { it.put("text", "a b").put("clusters", JSONArray()
                .put(diagramCluster(0, 1)).put(diagramCluster(2, 3))) },
            "split surrogate" to { it.put("text", "\uD83D\uDE00").put("clusters", JSONArray()
                .put(diagramCluster(0, 1)).put(diagramCluster(1, 2))) }
        )
        for ((label, mutate) in bad) {
            val wire = diagramGeometryWire()
            mutate(wire)
            val failure = assertThrows(label, IOException::class.java) { DiagramTextGeometry.read(wire) }
            assertEquals(label, "The diagram selection geometry is invalid", failure.message)
        }
        val conflicting = diagramGeometryWire("a\u0301", JSONArray()
            .put(diagramCluster(0, 1)).put(diagramCluster(1, 2, rtl = true)))
        val directionFailure = assertThrows(IOException::class.java) { DiagramTextGeometry.read(conflicting) }
        assertEquals("The diagram selection geometry has inconsistent grapheme direction", directionFailure.message)
        val boundaries = requireNotNull(DiagramTextGeometry.read(diagramGeometryWire("a", JSONArray()
            .put(diagramCluster(0, 1, 0.0, 0.0, 1.0, 1.0)))).pageText)
        assertEquals("a", boundaries.text)
        assertNull(nativePageAllSelection(0, boundaries))
    }
}
