package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.SystemClock
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.lifecycleScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.SheetFrame
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppAppearanceStore
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.state.SheetPosition
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.controls.textSurfaceRange
import smallthingz.ui.graphics.NoiseDrawable
import smallthingz.ui.graphics.NoiseTexture

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class WorksheetPaperWindowTest {
    @Test(timeout = 55_000)
    fun bundledOdsPaperChangesWithoutChangingEitherWorksheetThumbGrain() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val nonce = args.getString("alldocEvidenceNonce")
        assumeTrue("Supply a fresh worksheet paper evidence nonce", nonce != null)
        require(requireNotNull(nonce).matches(Regex("[a-f0-9]{32}")))
        require(listOf("listener", "alldocDisplayId", "alldocHeadless").none(args::containsKey))
        checkOwnedPdfWindowFixtureAdmission()
        val directory = File(instrumentation.targetContext.cacheDir, "worksheet-paper-$nonce")
        check(directory.mkdir()) { "Evidence nonce was already used" }
        val app = AppAppearance(AppTheme.DARK, paper = false, tint = false)
        val off = ThemeSettings(ReadingMode.ADAPTIVE_LIGHT, paper = false, tint = false, paperRoughness = 100)
        val flatPaper = DocumentColors.palette(off).background
        val pose = SheetPosition(0, 360.0, 336.0, 1.25f)
        val phases = JSONArray()
        val report = JSONObject().put("schema", 1).put("nonce", nonce).put("status", "failed")
            .put("appTheme", app.theme.name).put("appPaper", app.paper).put("appTint", app.tint)
            .put("documentMode", off.mode.name).put("documentRoughness", off.paperRoughness).put("phases", phases)
        var failure: Throwable? = null
        try {
            NoiseTexture.prepare()
            val shaderDeadline = SystemClock.uptimeMillis() + 5_000
            while (NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND) == null) {
                check(SystemClock.uptimeMillis() < shaderDeadline) { "Foreground grain shader unavailable" }
                SystemClock.sleep(16)
            }
            ReaderPersistenceTest().Fixture().use { fixture ->
                val name = "office-guide.ods"
                val source = File(fixture.context.filesDir, name)
                instrumentation.targetContext.assets.open("examples/office/$name").use { input ->
                    source.outputStream().use { input.copyTo(it) }
                }
                val sha = fileHash(source)
                assertEquals("0b34b703b092b2aae9c279b2e28eb1fa7445656e920c96a7838b87630f651167", sha)
                report.put("sourceSha256", sha).put("sourceBytes", source.length())
                    .put("targetApkSha256", fileHash(File(instrumentation.targetContext.applicationInfo.sourceDir)))
                    .put("testApkSha256", fileHash(File(instrumentation.context.applicationInfo.sourceDir)))
                fixture.store.saveCopySettings(CopySettings(enabled = false))
                AppAppearanceStore(fixture.context).writeAppearance(app)
                fixture.launch(width = 0)
                fixture.act { it.setAppearance(off) }
                fixture.stateBarrier()
                fixture.act { it.open(Uri.fromFile(source), mimeHint = "application/vnd.oasis.opendocument.spreadsheet") }
                fixture.await { !it.loading && it.sheetMode && it.sheetGeometry != null && it.documentHash == sha }
                val reader = fixture.reader
                var epoch = 0L
                fixture.act {
                    epoch = it.documentId
                    assertEquals("ODS", it.info?.format)
                    it.updateSheetPosition(pose, epoch)
                }
                launchReaderTestActivity().use { scenario ->
                    var route: NativeReaderDocumentRoute? = null
                    var binder: Job? = null
                    lateinit var owner: ReaderTestActivity
                    lateinit var worksheet: NativeWorksheetView
                    lateinit var dock: NativeDocumentChrome
                    try {
                        scenario.onActivity { activity ->
                            owner = activity
                            val mounted = NativeReaderDocumentRoute(activity, reader, {}, {}, {})
                            route = mounted
                            activity.setContentView(mounted.view)
                            mounted.bind(true)
                            worksheet = nativeTestViews(mounted.view).filterIsInstance<NativeWorksheetView>().single()
                            dock = nativeTestViews(mounted.view).filterIsInstance<NativeDocumentChrome>().single()
                            val probeInk = Color.rgb(32, 32, 32)
                            val appPalette = NativeControlStyle(NativeReaderTheme.palette(activity, app)).palette
                            val painted = AllDocAppearance.foregroundBackground(appPalette, probeInk).paintedTextSurface
                            assertTrue("App preset must supply foreground grain",
                                painted != 0L && painted != textSurfaceRange(probeInk))
                            binder = activity.lifecycleScope.launch { reader.changes.collect { mounted.bind(true) } }
                        }

                        var baseline: Placement? = null
                        var first: List<Axis>? = null
                        var originalPaper: IntArray? = null
                        for ((name, enabled) in listOf("paper-off" to false, "paper-on" to true, "paper-off-again" to false)) {
                            val settings = off.copy(paper = enabled)
                            val phase = JSONObject().put("phase", name).put("paper", enabled)
                            phases.put(phase)
                            fixture.act { it.setAppearance(settings, epoch) }
                            fun current(activity: ReaderTestActivity): Sample? {
                                assertNull(reader.error)
                                assertNull(reader.sheetsError)
                                assertEquals(epoch, reader.documentId)
                                assertEquals(sha, reader.documentHash)
                                assertEquals(app, reader.appAppearance)
                                if (activity !== owner || worksheet.rootView !== activity.window.decorView ||
                                    !worksheet.isShown || !worksheet.hasWindowFocus() || !worksheet.isHardwareAccelerated ||
                                    worksheet.isLayoutRequested || reader.effectiveSettings != settings || reader.sheetsLoading ||
                                    reader.sheetPosition != pose || worksheet.currentPosition != pose) return null
                                val sheet = reader.sheetGeometry?.sheet ?: return null
                                check(sheet.freezeRows == 0 && sheet.freezeColumns == 0)
                                val frame = reader.sheetFrame ?: return null
                                val density = worksheet.resources.displayMetrics.density
                                val scale = worksheetScale(pose.zoom, density.toDouble())
                                if (frame.viewport.sheet != pose.sheet || frame.viewport.scale != scale) return null
                                val origin = IntArray(2).also(worksheet::getLocationInWindow)
                                val window = Rect(origin[0], origin[1], origin[0] + worksheet.width, origin[1] + worksheet.height)
                                val visible = Rect()
                                if (!worksheet.getLocalVisibleRect(visible) ||
                                    !visible.contains(0, 0, worksheet.width, worksheet.height)) return null
                                val header = worksheet.headerSize
                                val body = worksheet.bodySize
                                val ring = if (worksheet.isFocused && !worksheet.isInTouchMode) 2f * density else 0f
                                val left = maxOf(header.x, ring)
                                val top = maxOf(header.y, ring)
                                val right = minOf(header.x + body.width, worksheet.width - ring)
                                val bottom = minOf(header.y + body.height, worksheet.height - ring)
                                val h = worksheetThumb(pose.x, body.width / scale, sheet.width, (right - left).toDouble())
                                    ?: return null
                                val v = worksheetThumb(pose.y, body.height / scale, sheet.height, (bottom - top).toDouble())
                                    ?: return null
                                val thickness = 3f * density
                                val horizontal = thumbInterior(left + h.first.toFloat(), h.second.toFloat(), bottom, thickness, true)
                                val vertical = thumbInterior(top + v.first.toFloat(), v.second.toFloat(), right, thickness, false)
                                val paper = Rect(left.toInt() + 32, top.toInt() + 32, right.toInt() - 32, bottom.toInt() - 32)
                                if (paper.width() < 64 || paper.height() < 64) return null
                                paper.set(paper.centerX() - 12, paper.centerY() - 12, paper.centerX() + 12, paper.centerY() + 12)
                                val chrome = Rect()
                                val hasDock = dock.visibleDockBounds(chrome)
                                if (hasDock) {
                                    val decorOrigin = IntArray(2).also(activity.window.decorView::getLocationInWindow)
                                    chrome.offset(decorOrigin[0], decorOrigin[1])
                                }
                                for (rect in listOf(horizontal, vertical, paper)) {
                                    if (rect.isEmpty || !visible.contains(rect) ||
                                        hasDock && Rect.intersects(chrome, Rect(rect).apply { offset(window.left, window.top) })) return null
                                }
                                return Sample(Placement(window, pose, header, body, scale, horizontal, vertical, paper), frame)
                            }

                            val timeout = SystemClock.uptimeMillis() + 7_500
                            val paperBase = DocumentColors.palette(settings).background
                            val thumbBase = if (ColorUtils.calculateLuminance(paperBase) > .5) 0x73000000 else 0x73ffffff
                            while (true) {
                                check(SystemClock.uptimeMillis() < timeout) { "No committed worksheet Paper=$enabled frame" }
                                lateinit var observed: Sample
                                val image = copyOwnedCommittedReaderWindow(scenario, worksheet, name, { it.placement.window },
                                    deadline = timeout) { activity -> current(activity)?.also { observed = it } }
                                try {
                                    val placement = observed.placement
                                    val regions = listOf(placement.horizontal, placement.vertical, placement.paper)
                                    var underlay: List<IntArray>? = null
                                    scenario.onActivity { activity ->
                                        if (current(activity) == observed) underlay = regions.map { backing(observed, it) }
                                    }
                                    val backing = underlay ?: continue
                                    val rendered = regions.map { pixels(image, it) }
                                    val paper = rendered.last()
                                    val referencePaper = originalPaper ?: paper
                                    val plainLocations = paper.indices.filter { referencePaper[it] == flatPaper }
                                    if (plainLocations.size < 64) continue
                                    val levels = plainLocations.map { Color.red(paper[it]) }.distinct()
                                    val ready = if (enabled) levels.size >= 4 &&
                                        levels.min() < Color.red(paperBase) - 1 && levels.max() > Color.red(paperBase) + 1 &&
                                        plainLocations.all { closeRgb(paper[it], paperBase, 11) }
                                    else plainLocations.all { paper[it] == flatPaper }
                                    if (!ready) continue
                                    assertTrue("Paper probe must agree with the committed sheet raster",
                                        paper.indices.all { closeRgb(paper[it], backing.last()[it], 1) })
                                    baseline?.let { assertEquals("Worksheet geometry or pose changed on Paper toggle", it, placement) }
                                    baseline = baseline ?: placement
                                    originalPaper = originalPaper ?: paper
                                    if (name == "paper-off-again") assertArrayEquals(referencePaper, paper)
                                    val axes = rendered.take(2).mapIndexed { i, thumb ->
                                        axis(thumb, backing[i], thumbBase, if (i == 0) "horizontal" else "vertical")
                                    }
                                    first?.let { reference ->
                                        axes.zip(reference).forEach { (actual, previous) ->
                                            assertEquals(actual.name, previous.name)
                                            assertTrue("App grain changed with document Paper on ${actual.name}",
                                                actual.residual.indices.all { abs(actual.residual[it] - previous.residual[it]) <= 2 })
                                            assertSameGrainOrder(previous, actual)
                                            if (name == "paper-off-again") {
                                                assertArrayEquals("Restored ${actual.name} backing", previous.underlay, actual.underlay)
                                                assertArrayEquals("Restored ${actual.name} thumb RGB", previous.pixels, actual.pixels)
                                            }
                                        }
                                    }
                                    first = first ?: axes
                                    val png = File(directory, "$name.png")
                                    check(png.createNewFile())
                                    png.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                                    phase.put("png", png.name).put("sha256", fileHash(png)).put("pose", pose.toString())
                                        .put("window", placement.window.flattenToString())
                                        .put("paperRoi", placement.paper.flattenToString()).put("paperLevels", levels.size)
                                        .put("horizontalRoi", placement.horizontal.flattenToString())
                                        .put("verticalRoi", placement.vertical.flattenToString())
                                        .put("horizontalResidualSpan", axes[0].span).put("verticalResidualSpan", axes[1].span)
                                    break
                                } finally { image.recycle() }
                            }
                        }
                    } finally {
                        scenario.onActivity { binder?.cancel(); route?.dispose() }
                    }
                }
                assertEquals(sha, fileHash(source))
                report.put("sourceUnchanged", true).put("status", "passed")
            }
        } catch (error: Throwable) {
            failure = error
            report.put("error", error.toString())
            throw error
        } finally {
            try {
                val partial = File(directory, "report.json.part")
                partial.writeText(report.toString(2))
                check(partial.renameTo(File(directory, "report.json")))
            } catch (writeFailure: Throwable) {
                failure?.addSuppressed(writeFailure) ?: throw writeFailure
            }
        }
    }

    private data class Placement(val window: Rect, val pose: SheetPosition, val header: WorksheetPoint,
        val body: WorksheetSize, val scale: Double, val horizontal: Rect, val vertical: Rect, val paper: Rect)
    private data class Sample(val placement: Placement, val frame: SheetFrame)
    private data class Axis(val name: String, val pixels: IntArray, val underlay: IntArray, val residual: List<Int>, val span: Int)

    private fun thumbInterior(along: Float, length: Float, edge: Float, thickness: Float, horizontal: Boolean): Rect {
        // Select straight, fully covered pixels, away from the rounded thumb and track edges.
        val margin = thickness / 2f + 2f
        val first = ceil(along + margin).toInt()
        val last = floor(along + length - margin).toInt()
        val crossStart = ceil(edge - thickness).toInt()
        val crossEnd = floor(edge).toInt()
        return if (horizontal) Rect(first, crossStart, last, crossEnd) else Rect(crossStart, first, crossEnd, last)
    }

    private fun backing(sample: Sample, rect: Rect): IntArray {
        // Read the already-published paper underneath the sampled thumb, without rendering another sheet.
        val bitmap = Bitmap.createBitmap(rect.width(), rect.height(), Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            val placement = sample.placement
            val scale = placement.scale
            for (region in sample.frame.regions) {
                check(!region.bitmap.isRecycled)
                val tile = region.viewport
                if (tile.sheet != placement.pose.sheet) continue
                val ratio = scale / tile.scale
                val x = placement.header.x + (tile.x - placement.pose.x) * scale
                val y = placement.header.y + (tile.y - placement.pose.y) * scale
                val target = RectF(x.toFloat(), y.toFloat(), (x + region.bitmap.width * ratio).toFloat(),
                    (y + region.bitmap.height * ratio).toFloat())
                target.offset(-rect.left.toFloat(), -rect.top.toFloat())
                if (RectF.intersects(target, RectF(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat())))
                    canvas.drawBitmap(region.bitmap, null, target, paint)
            }
            return pixels(bitmap, Rect(0, 0, bitmap.width, bitmap.height)).also { values ->
                check(values.all { Color.alpha(it) == 255 }) { "The committed tiles do not cover the sampled worksheet" }
            }
        } finally { bitmap.recycle() }
    }

    private fun axis(thumb: IntArray, underlay: IntArray, flat: Int, name: String): Axis {
        assertTrue("The $name sample must cover an opaque straight span",
            thumb.size >= 8 && thumb.all { Color.alpha(it) == 255 })
        // The thumb preserves its fractional alpha. Subtract the flat composite at each point
        // so changes in exposed document paper cannot masquerade as a change in app grain.
        val flatPixels = underlay.map { ColorUtils.compositeColors(flat, it) }
        // At the restrained foreground intensity even a white grain texel cannot move a
        // fully covered 115/255-alpha thumb far from its flat blend. Missing/opaque paint
        // fails this bound independently of the spread and paper-on comparisons.
        assertTrue("$name pixels must remain in the translucent thumb ink range",
            thumb.indices.all { closeRgb(thumb[it], flatPixels[it], 8) })
        val residual = thumb.indices.map { i -> Color.red(thumb[i]) - Color.red(flatPixels[i]) }
        val span = residual.max() - residual.min()
        assertTrue("$name thumb has no grain above compositing rounding: $residual",
            span >= 2 && residual.any { abs(it) >= 3 })
        return Axis(name, thumb, underlay, residual, span)
    }

    private fun assertSameGrainOrder(reference: Axis, actual: Axis) {
        // A per-pixel rounding allowance alone permits a low/high inversion. Compare
        // fixed baseline texel groups, with at least four points on each side.
        val ordered = reference.residual.indices.sortedBy { reference.residual[it] }
        val count = (ordered.size / 4).coerceAtLeast(4)
        val low = ordered.take(count)
        val high = ordered.takeLast(count)
        fun contrast(axis: Axis) = high.map { axis.residual[it] }.average() -
            low.map { axis.residual[it] }.average()
        assertTrue("The baseline ${reference.name} must separate low/high grain groups", contrast(reference) >= 1.5)
        assertTrue("The ${actual.name} grain groups must retain their order and contrast", contrast(actual) >= 1.0)
    }

    private fun closeRgb(a: Int, b: Int, tolerance: Int) = Color.alpha(a) == 255 && Color.alpha(b) == 255 &&
        abs(Color.red(a) - Color.red(b)) <= tolerance && abs(Color.green(a) - Color.green(b)) <= tolerance &&
        abs(Color.blue(a) - Color.blue(b)) <= tolerance

    private fun pixels(image: Bitmap, rect: Rect) = IntArray(rect.width() * rect.height()).also {
        image.getPixels(it, 0, rect.width(), rect.left, rect.top, rect.width(), rect.height())
    }

    private fun fileHash(file: File) = file.inputStream().use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = ByteArray(8_192)
        while (true) {
            val count = input.read(bytes)
            if (count < 0) break
            digest.update(bytes, 0, count)
        }
        digest.digest().toHexString()
    }
}
