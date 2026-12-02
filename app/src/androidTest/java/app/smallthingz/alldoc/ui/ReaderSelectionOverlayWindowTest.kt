package app.smallthingz.alldoc.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.graphics.ColorUtils
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.DigestOutputStream
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.alldoc.AllDocSelectionHandlePainter
import smallthingz.ui.components.NativeColorScheme
import smallthingz.ui.components.NativeGrainPreset
import smallthingz.ui.graphics.NoiseDrawable
import smallthingz.ui.graphics.NoiseTexture

/** Runs the shared reader overlay painter in a fixture-owned hardware window. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class ReaderSelectionOverlayWindowTest {
    @Test(timeout = 60_000)
    fun selectionGrainStaysInViewSpaceAndPreservesPagePaperAndText() {
        val evidence = CaptureEvidence.open()
        withEvidence(evidence) { runRegression(evidence) }
    }

    @Test(timeout = 10_000)
    fun reportCollisionAfterSyncedCapturePreservesRecoveryAndCheckpoint() {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val directory = Files.createTempDirectory(cache.toPath(), "reader-selection-report-test-").toFile()
        try {
            val collision = "report.checkpoint-03.json"
            val sentinel = "unrelated target"
            val evidence = CaptureEvidence(directory, "0123456789abcdef0123456789abcdef") { target ->
                if (target.name == collision) {
                    check(target.createNewFile())
                    target.writeText(sentinel)
                }
            }
            val phase = Phase(Pose.FIT, patterned = false, ink = Ink.FLAT)
            val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            val failure = try {
                runCatching {
                    withEvidence(evidence) {
                        evidence.begin(phase)
                        evidence.retain(phase, Stamp(phase, 1, Rect(0, 0, 2, 2)), bitmap)
                    }
                }.exceptionOrNull()
            } finally {
                bitmap.recycle()
            }
            assertTrue("Expected the injected no-replace collision: $failure",
                failure is ErrnoException && failure.errno == OsConstants.EEXIST)
            assertEquals(sentinel, File(directory, collision).readText())
            assertFalse(File(directory, "report.json").exists())

            val checkpointName = "report.checkpoint-02.json"
            val checkpoint = JSONObject(File(directory, checkpointName).readText())
            val interruptedName = "$collision.part"
            val interrupted = JSONObject(File(directory, interruptedName).readText())
            val recovery = JSONObject(File(directory, "report.failure.json").readText())
            assertEquals("running", checkpoint.getString("status"))
            val before = checkpoint.getJSONArray("phases").getJSONObject(0)
            assertEquals("capture-pending", before.getString("status"))
            assertFalse(before.has("pngSha256"))
            assertEquals("failed", recovery.getString("status"))
            assertEquals("capture-fit-plain-flat", recovery.getString("stage"))
            assertEquals("cache/${directory.name}/$checkpointName", recovery.getString("lastCheckpointPath"))
            assertEquals("cache/${directory.name}/$interruptedName", recovery.getString("interruptedReportPart"))
            assertEquals("cache/${directory.name}/$collision", recovery.getString("failedReportTarget"))
            assertEquals(ErrnoException::class.java.name, recovery.getJSONObject("failure").getString("type"))

            val png = File(directory, "fit-plain-flat.png")
            val actualHash = sha256Hex(MessageDigest.getInstance("SHA-256").digest(png.readBytes()))
            for (snapshot in listOf(interrupted, recovery)) {
                val captured = snapshot.getJSONArray("phases").getJSONObject(0)
                assertEquals("retained-unscored", captured.getString("status"))
                assertEquals(actualHash, captured.getString("pngSha256"))
                assertEquals(png.length(), captured.getLong("pngBytes"))
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun withEvidence(evidence: CaptureEvidence?, block: () -> Unit) {
        try {
            evidence?.start()
            block()
            evidence?.finishSuccess()
        } catch (failure: Throwable) {
            if (evidence != null) {
                // FileChannel can leave the interrupt set after a failed write. Restore it
                // after the separate failure publication so it cannot abort that attempt on entry.
                val interrupted = Thread.interrupted()
                try {
                    evidence.finishFailure(failure)
                } catch (reportFailure: Throwable) {
                    if (reportFailure !== failure) failure.addSuppressed(reportFailure)
                } finally {
                    if (interrupted) Thread.currentThread().interrupt()
                }
            }
            throw failure
        }
    }

    private fun runRegression(evidence: CaptureEvidence?) {
        ReaderFixtureIsolation.admit().use({ evidence?.bindFixture(it) }) { scenario ->
            lateinit var scene: SelectionView
            scenario.onActivity { activity ->
                activity.verifyTestDisplay()
                val root = FrameLayout(activity)
                scene = SelectionView(activity)
                root.addView(scene, FrameLayout.LayoutParams(WIDTH, HEIGHT, Gravity.CENTER))
                activity.setContentView(root, ViewGroup.LayoutParams(-1, -1))
                evidence?.recordWindowOwner(activity)
            }

            val shots = Pose.values().associateWith { pose ->
                val plain = PaperShots(
                    flat = capture(scenario, scene, Phase(pose, patterned = false, ink = Ink.FLAT), evidence),
                    grain = capture(scenario, scene, Phase(pose, patterned = false, ink = Ink.GRAIN), evidence),
                )
                val patterned = PaperShots(
                    flat = capture(scenario, scene, Phase(pose, patterned = true, ink = Ink.FLAT), evidence),
                    grain = capture(scenario, scene, Phase(pose, patterned = true, ink = Ink.GRAIN), evidence),
                )
                evidence?.stage("paper-and-text-${pose.name.lowercase()}")
                assertPaperAndText(pose, plain, patterned)
                plain
            }
            val fit = shots.getValue(Pose.FIT)
            val zoom = shots.getValue(Pose.ZOOM)
            val pan = shots.getValue(Pose.PAN)
            val reference = capture(scenario, scene, Phase(Pose.FIT, patterned = false, ink = Ink.VIEW_REFERENCE), evidence)
            evidence?.stage("cross-phase-assertions")
            assertAligned(fit, PaperShots(fit.flat, reference))
            assertPoseMovesSelection(fit, zoom, pan)
            assertAligned(fit, zoom)
            assertAligned(zoom, pan)

            // At this zoom the pan moves the document by +18, -9 window pixels.
            // A document-anchored shader would align at these displaced coordinates.
            var documentPhaseMismatches = 0
            for (y in 52 until 69) for (x in 88 until 258) {
                if (residualDistance(zoom, x, y, pan, x + 18, y - 9) > PHASE_TOLERANCE) {
                    documentPhaseMismatches++
                }
            }
            assertTrue("Pan control must distinguish view phase from document phase: $documentPhaseMismatches",
                documentPhaseMismatches >= 128)
            evidence?.assertionsPassed()
        }
    }

    private fun capture(
        scenario: ActivityScenario<ReaderTestActivity>,
        scene: SelectionView,
        phase: Phase,
        evidence: CaptureEvidence?,
    ): Shot {
        evidence?.begin(phase)
        scenario.onActivity { scene.publish(phase) }
        val readyBy = SystemClock.uptimeMillis() + 5_000
        // Do not force redraws or poll the shader. The painter's normal owner invalidation
        // must take a pending frame to a draw that actually enters the ready path.
        var ready = false
        while (!ready && SystemClock.uptimeMillis() < readyBy) {
            scenario.onActivity { ready = scene.sample(it) != null }
            if (!ready) SystemClock.sleep(16)
        }
        assertTrue("$phase did not draw on the hardware Canvas with the requested grain state", ready)

        val capture = copyOwnedSettledReaderWindow(scenario, scene, phase.toString(), Stamp::window,
            stamp = scene::sample)
        try {
            evidence?.retain(phase, capture.frame, capture.bitmap)
            assertEquals(phase, capture.frame.phase)
            assertEquals("$phase must copy one window pixel per sample", WIDTH, capture.bitmap.width)
            assertEquals(HEIGHT, capture.bitmap.height)
            val pixels = IntArray(WIDTH * HEIGHT)
            capture.bitmap.getPixels(pixels, 0, WIDTH, 0, 0, WIDTH, HEIGHT)
            return Shot(capture.frame, pixels)
        } finally {
            capture.bitmap.recycle()
        }
    }

    private fun assertPaperAndText(pose: Pose, plain: PaperShots, patterned: PaperShots) {
        val window = plain.flat.frame.window
        for (shot in listOf(plain.grain, patterned.flat, patterned.grain)) {
            assertEquals("$pose paper/grain changed the window sampling origin", window, shot.frame.window)
        }
        var visibleGrain = 0
        var minBlueGrain = 0
        var maxRedGrain = 0
        var darkPaperSamples = 0
        var lightPaperSamples = 0
        val selectedPlain = ColorUtils.compositeColors(SELECTION_INK, PLAIN_PAPER)
        for (y in 59 until 78) for (x in 85 until 307) {
            assertColorNear("$pose plain selection at $x,$y", selectedPlain, plain.flat[x, y])
            if (distance(plain.flat[x, y], plain.grain[x, y]) > PHASE_TOLERANCE) visibleGrain++
            // Black grain has more room in blue and white grain has more room in red.
            minBlueGrain = minOf(minBlueGrain, residual(plain, x, y, 0))
            maxRedGrain = maxOf(maxRedGrain, residual(plain, x, y, 16))
            val paper = patternAtInterior(pose, x) ?: continue
            if (paper == PAPER_DARK) darkPaperSamples++ else lightPaperSamples++
            assertColorNear("$pose patterned selection at $x,$y",
                ColorUtils.compositeColors(SELECTION_INK, paper), patterned.flat[x, y])
            assertTrue("$pose grain responds to the paper under the selection at $x,$y",
                residualDistance(plain, x, y, patterned, x, y) <= PAPER_TOLERANCE)
        }
        assertTrue("$pose needs both paper colors under the selection", minOf(darkPaperSamples, lightPaperSamples) >= 256)
        assertTrue("$pose needs spatially varying visible foreground grain " +
            "(changed=$visibleGrain blueMin=$minBlueGrain redMax=$maxRedGrain)",
            visibleGrain >= 256 && minBlueGrain < -1 && maxRedGrain > 1)

        // This band is on the paper and outside the selection for every pose.
        for (y in 28 until 35) for (x in 85 until 307) {
            assertColorNear("$pose plain page guard", PLAIN_PAPER, plain.flat[x, y])
            assertEquals("$pose grain escaped into the plain page at $x,$y", plain.flat[x, y], plain.grain[x, y])
            assertEquals("$pose grain escaped into the patterned page at $x,$y",
                patterned.flat[x, y], patterned.grain[x, y])
            patternAtInterior(pose, x)?.let { assertColorNear("$pose paper change at $x,$y", it, patterned.flat[x, y]) }
        }
        assertReadableGlyphs(pose, plain, patterned)
    }

    private fun assertReadableGlyphs(pose: Pose, plain: PaperShots, patterned: PaperShots) {
        val glyphRows = ceil(pose.viewY(79f)).toInt() until floor(pose.viewY(105f)).toInt()
        val glyphColumns = ceil(pose.viewX(82f)).toInt() until minOf(WIDTH - 2, floor(pose.viewX(264f)).toInt())
        val selectedGlyph = ColorUtils.compositeColors(SELECTION_INK, DOCUMENT_TEXT)
        var cores = 0
        var brightestGlyph = 0.0
        var darkestSelectedPaper = 1.0
        for (y in glyphRows) for (x in glyphColumns) {
            // Use the flat frame to locate fully covered glyph pixels, before inspecting grain.
            if (distance(plain.flat[x, y], selectedGlyph) > 2) continue
            if (patternAtInterior(pose, x) == null) continue
            cores++
            for (shot in listOf(plain.grain, patterned.grain)) {
                brightestGlyph = maxOf(brightestGlyph, ColorUtils.calculateLuminance(shot[x, y]))
            }
            // The blank selection band at this x has the same paper stripe and full mask alpha.
            darkestSelectedPaper = minOf(darkestSelectedPaper, ColorUtils.calculateLuminance(plain.grain[x, 65]),
                ColorUtils.calculateLuminance(patterned.grain[x, 65]))
            assertColorNear("$pose paper altered the flat glyph core", selectedGlyph, patterned.flat[x, y])
            assertTrue("$pose paper altered grain on the glyph core at $x,$y",
                residualDistance(plain, x, y, patterned, x, y) <= PAPER_TOLERANCE)
        }
        val contrast = (darkestSelectedPaper + .05) / (brightestGlyph + .05)
        assertTrue("$pose selected glyph cores=$cores contrast=$contrast", cores >= 64 && contrast >= 4.5)
    }

    private fun assertPoseMovesSelection(fit: PaperShots, zoom: PaperShots, pan: PaperShots) {
        val selected = ColorUtils.compositeColors(SELECTION_INK, PLAIN_PAPER)
        for (x in 85 until 145) {
            assertColorNear("Fit below the selection top", PLAIN_PAPER, fit.flat[x, 52])
            assertColorNear("Zoom moves the selection over the first probe", selected, zoom.flat[x, 52])
            assertColorNear("Zoom leaves the second probe bare", PLAIN_PAPER, zoom.flat[x, 42])
            assertColorNear("Pan moves the selection over the second probe", selected, pan.flat[x, 42])
        }
    }

    private fun assertAligned(first: PaperShots, second: PaperShots) {
        val a = first.grain.frame
        val b = second.grain.frame
        assertEquals("Window moved between ${a.phase} and ${b.phase}", a.window, b.window)
        for (y in 59 until 78) for (x in 85 until 307) {
            assertTrue("${a.phase} to ${b.phase} grain phase drift at window pixel " +
                "${a.window.left + x},${a.window.top + y}",
                residualDistance(first, x, y, second, x, y) <= PHASE_TOLERANCE)
        }
    }

    private fun patternAtInterior(pose: Pose, x: Int): Int? {
        val documentX = ((x + .5f - VIEW_X) / VIEW_SCALE - pose.x) / pose.scale
        val stripe = floor(documentX / STRIPE).toInt()
        val offset = documentX - stripe * STRIPE
        return if (offset in 2f..(STRIPE - 2f)) paperStripe(stripe) else null
    }

    private enum class Pose(val scale: Float, val x: Float, val y: Float) {
        FIT(1f, 6f, 4f), ZOOM(1.375f, -60f, -23f), PAN(1.375f, -44f, -31f);

        fun viewX(documentX: Float) = VIEW_X + VIEW_SCALE * (x + scale * documentX)
        fun viewY(documentY: Float) = VIEW_Y + VIEW_SCALE * (y + scale * documentY)

        fun apply(canvas: Canvas) {
            canvas.translate(x, y)
            canvas.scale(scale, scale)
        }
    }

    private enum class Ink { FLAT, GRAIN, VIEW_REFERENCE }
    private data class Phase(val pose: Pose, val patterned: Boolean, val ink: Ink)
    private data class Draw(val revision: Int, val phase: Phase, val passes: Int, val admitted: Boolean)
    private data class Stamp(val phase: Phase, val revision: Int, val window: Rect)
    private data class Shot(val frame: Stamp, val pixels: IntArray) {
        operator fun get(x: Int, y: Int) = pixels[y * WIDTH + x]
    }
    private data class PaperShots(val flat: Shot, val grain: Shot)

    private class CaptureEvidence(
        private val directory: File,
        private val nonce: String,
        private val beforeReportLink: (File) -> Unit = {},
    ) {
        private var checkpoints = 0
        private var publicationTarget: String? = null
        private var ownedReportPart: String? = null
        private val records = buildList {
            for (pose in Pose.values()) for (patterned in listOf(false, true)) {
                add(Phase(pose, patterned, Ink.FLAT))
                add(Phase(pose, patterned, Ink.GRAIN))
            }
            add(Phase(Pose.FIT, patterned = false, ink = Ink.VIEW_REFERENCE))
        }.associateWith { phase ->
            JSONObject().put("expected", phaseJson(phase)).put("status", "not-started")
                .put("pngName", "${captureName(phase)}.png")
        }
        private val report = JSONObject().put("schema", 2).put("nonce", nonce)
            .put("status", "running").put("stage", "fixture-admission").put("assertions", "pending")
            .put("visualReview", "pending").put("maximumPngs", records.size)
            .put("reportPath", artifactPath(SUCCESS_REPORT))
            .put("failureReportPath", artifactPath(FAILURE_REPORT))
            .put("lastCheckpointPath", JSONObject.NULL)
            .put("maximumCheckpoints", MAX_CHECKPOINTS)
            .put("captureMethod", "strict owned committed hardware-window PixelCopy")
            .put("fixtureIsolationBinding", JSONObject.NULL).put("fixtureBindingNonceJoin", JSONObject.NULL)
            .put("roiCoordinateSpace", "PNG pixels, origin at windowBounds.left/top")
            .put("entryCanvas", JSONObject().put("x", VIEW_X.toDouble()).put("y", VIEW_Y.toDouble())
                .put("scale", VIEW_SCALE.toDouble()))
            .put("phaseTolerance", PHASE_TOLERANCE).put("paperTolerance", PAPER_TOLERANCE)
            .put("phases", JSONArray(records.values.toList()))

        fun start() = checkpoint()

        fun bindFixture(binding: JSONObject) {
            val bindingNonce = binding.getString("nonce")
            val matches = bindingNonce == nonce
            report.put("fixtureBindingNonceJoin", JSONObject().put("evidenceNonce", nonce)
                .put("fixtureBindingNonce", bindingNonce).put("matched", matches))
            check(matches) { "Fixture binding nonce differs from the evidence nonce" }
            report.put("fixtureIsolationBinding", binding)
            checkpoint()
        }

        // Collect only owned window metadata on the Activity thread. File writes happen
        // on the test thread before the first capture.
        fun recordWindowOwner(activity: ReaderTestActivity) {
            report.put("fixtureTaskId", activity.taskId)
                .put("fixtureComponent", activity.componentName.flattenToString())
                .put("displayId", activity.window.decorView.display?.displayId ?: JSONObject.NULL)
        }

        fun stage(value: String) {
            report.put("stage", value)
            checkpoint()
        }

        fun begin(phase: Phase) {
            val record = records.getValue(phase)
            check(record.getString("status") == "not-started")
            record.put("status", "capture-pending")
            stage("capture-${captureName(phase)}")
        }

        fun retain(phase: Phase, frame: Stamp, bitmap: Bitmap) {
            val record = records.getValue(phase)
            val name = record.getString("pngName")
            val png = File(directory, name)
            record.put("status", "png-writing").put("pngPath", "cache/${directory.name}/$name")
            check(png.createNewFile()) { "Refusing to overwrite $name" }
            val digest = MessageDigest.getInstance("SHA-256")
            png.outputStream().use { output ->
                val encoded = DigestOutputStream(output, digest)
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, encoded)) { "PNG encoding failed for $name" }
                encoded.flush()
                output.fd.sync()
            }
            record.put("pngSha256", sha256Hex(digest.digest()))
                .put("pngBytes", png.length()).put("width", bitmap.width).put("height", bitmap.height)
                .put("status", "retained-unscored")
            // Publish the PNG path and hash before collecting metadata or scoring any pixels.
            checkpoint()
            record.put("actual", phaseJson(frame.phase)).put("revision", frame.revision)
                .put("windowBounds", rectJson(frame.window))
                .put("rois", regions(frame.phase))
            checkpoint()
        }

        fun assertionsPassed() {
            check(records.values.all { it.getString("status") == "retained-unscored" }) {
                "The evidence plan has an unretained capture"
            }
            report.put("assertions", "passed")
            records.values.forEach { it.put("status", "assertions-passed") }
            stage("fixture-teardown")
        }

        fun finishSuccess() {
            report.put("status", "passed").put("stage", "complete")
            publish(SUCCESS_REPORT)
        }

        fun finishFailure(failure: Throwable) {
            report.put("status", "failed").put("reportPath", artifactPath(FAILURE_REPORT))
                .put("failedReportTarget", publicationTarget?.let(::artifactPath) ?: JSONObject.NULL)
                .put("interruptedReportPart", ownedReportPart?.let(::artifactPath) ?: JSONObject.NULL)
                .put("failure", JSONObject().put("type", failure.javaClass.name)
                    .put("message", failure.message ?: "").put("stack", failure.stackTraceToString()))
            if (report.getString("assertions") == "pending") report.put("assertions", "incomplete")
            records.values.forEach { record ->
                when (record.getString("status")) {
                    "capture-pending" -> record.put("status", "capture-failed")
                    "png-writing" -> record.put("status", "png-retention-failed")
                    else -> Unit
                }
            }
            // A separate, exclusive name leaves the previous checkpoint and interrupted part intact.
            publish(FAILURE_REPORT)
        }

        private fun checkpoint() {
            check(checkpoints < MAX_CHECKPOINTS) { "Capture report exceeded its checkpoint plan" }
            val next = checkpoints + 1
            val name = "report.checkpoint-${next.toString().padStart(2, '0')}.json"
            publish(name)
            checkpoints = next
            report.put("lastCheckpointPath", artifactPath(name))
        }

        private fun artifactPath(name: String) = "cache/${directory.name}/$name"

        private fun publish(name: String) {
            val target = File(directory, name)
            val part = File(directory, "$name.part")
            publicationTarget = name
            ownedReportPart = null
            val bytes = ByteBuffer.wrap(report.toString(2).toByteArray(Charsets.UTF_8))
            FileChannel.open(part.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { output ->
                ownedReportPart = part.name
                while (bytes.hasRemaining()) output.write(bytes)
                output.force(true)
            }
            beforeReportLink(target)
            // Linking a complete same-directory file publishes it atomically without replacement.
            Os.link(part.absolutePath, target.absolutePath)
            publicationTarget = null
            ownedReportPart = null
            // The report is committed. Cleanup is best effort for this writer's staging alias.
            part.delete()
        }

        companion object {
            private const val SUCCESS_REPORT = "report.json"
            private const val FAILURE_REPORT = "report.failure.json"
            // Start, optional binding, three checkpoints per image, and five assertion/teardown stages.
            private const val MAX_CHECKPOINTS = 46

            fun open(): CaptureEvidence? {
                val nonce = InstrumentationRegistry.getArguments().getString("alldocEvidenceNonce") ?: return null
                require(nonce.matches(Regex("[0-9a-f]{32}"))) { "Expected a fresh, lowercase 32-hex evidence nonce" }
                val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
                    "reader-selection-overlay-$nonce")
                check(directory.mkdir()) { "Evidence nonce must be fresh" }
                return CaptureEvidence(directory, nonce)
            }

            private fun captureName(phase: Phase): String {
                val pose = phase.pose.name.lowercase()
                if (phase.ink == Ink.VIEW_REFERENCE) return "$pose-view-reference"
                val paper = if (phase.patterned) "patterned" else "plain"
                return "$pose-$paper-${phase.ink.name.lowercase()}"
            }

            private fun phaseJson(phase: Phase) = JSONObject().put("pose", phase.pose.name.lowercase())
                .put("scale", phase.pose.scale.toDouble()).put("x", phase.pose.x.toDouble())
                .put("y", phase.pose.y.toDouble()).put("patternedPaper", phase.patterned)
                .put("ink", phase.ink.name.lowercase())

            private fun rectJson(rect: Rect) = JSONObject().put("left", rect.left).put("top", rect.top)
                .put("right", rect.right).put("bottom", rect.bottom)

            private fun regions(phase: Phase): JSONObject {
                val rois = JSONObject().put("blankSelection", rectJson(Rect(85, 59, 307, 78)))
                if (phase.ink == Ink.VIEW_REFERENCE) return rois
                val pose = phase.pose
                return rois.put("barePaperGuard", rectJson(Rect(85, 28, 307, 35)))
                    .put("glyphSearch", rectJson(Rect(ceil(pose.viewX(82f)).toInt(), ceil(pose.viewY(79f)).toInt(),
                        minOf(WIDTH - 2, floor(pose.viewX(264f)).toInt()), floor(pose.viewY(105f)).toInt())))
                    .put("glyphBackdropRow", 65)
                    .put("zoomCoverageProbe", rectJson(Rect(85, 52, 145, 53)))
                    .put("panCoverageProbe", rectJson(Rect(85, 42, 145, 43)))
                    .put("shiftedControlZoom", rectJson(Rect(88, 52, 258, 69)))
                    .put("shiftedControlPan", rectJson(Rect(106, 43, 276, 60)))
            }
        }
    }

    private class SelectionView(context: Context) : View(context) {
        private val painter = AllDocSelectionHandlePainter()
        private val palette = NativeColorScheme.fallback(false).pageControls
        private val page = RectF(8f, 12f, 310f, 166f)
        private val selection = Path().apply {
            addRect(18f, 44f, 285f, 116f, Path.Direction.CW)
            addRect(214f, 109f, 290f, 128f, Path.Direction.CW)
        }
        private val selectionBounds = RectF().also { selection.computeBounds(it, true) }
        private val paperPaint = Paint()
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = DOCUMENT_TEXT
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textSize = 21f
        }
        private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = SELECTION_INK }
        private val referencePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
        }
        private var phase: Phase? = null
        private var revision = 0
        private var drawn: Draw? = null

        init { isForceDarkAllowed = false }

        fun publish(next: Phase) {
            revision++
            phase = next
            painter.bind(palette.copy(surfacePreset = NativeGrainPreset(0f, if (next.ink == Ink.GRAIN) 1f else 0f)))
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val current = phase ?: return
            drawn = null
            check(canvas.isHardwareAccelerated) { "SelectionView must draw on the window's hardware Canvas" }
            canvas.drawColor(Color.DKGRAY)
            val entry = canvas.save()
            try {
                // Put a fractional translation and non-unit scale on the actual painter entry CTM.
                // The document transform belongs inside the overlay callback.
                canvas.translate(VIEW_X, VIEW_Y)
                canvas.scale(VIEW_SCALE, VIEW_SCALE)
                val backdrop = canvas.save()
                try {
                    current.pose.apply(canvas)
                    canvas.clipRect(page)
                    if (current.patterned) {
                        for (stripe in 0..12) {
                            paperPaint.color = paperStripe(stripe)
                            canvas.drawRect(stripe * STRIPE, page.top, (stripe + 1) * STRIPE, page.bottom, paperPaint)
                        }
                    } else {
                        paperPaint.color = PLAIN_PAPER
                        canvas.drawRect(page, paperPaint)
                    }
                    canvas.drawText("SELECTED TEXT", 86f, 102f, textPaint)
                } finally {
                    canvas.restoreToCount(backdrop)
                }
                if (current.ink == Ink.VIEW_REFERENCE) {
                    drawReference(canvas)
                    drawn = Draw(revision, current, passes = 0, admitted = false)
                    return
                }
                var admitted = false
                var passes = 0
                painter.drawOverlay(canvas, this, inkBounds = {
                    admitted = true // Called only after shared grain is ready and the entry mapping is admitted.
                    RectF(current.pose.x + current.pose.scale * selectionBounds.left,
                        current.pose.y + current.pose.scale * selectionBounds.top,
                        current.pose.x + current.pose.scale * selectionBounds.right,
                        current.pose.y + current.pose.scale * selectionBounds.bottom)
                }) { overlay ->
                    passes++
                    current.pose.apply(overlay)
                    overlay.clipRect(page)
                    overlay.drawPath(selection, ink)
                }
                drawn = Draw(revision, current, passes, admitted)
            } finally {
                canvas.restoreToCount(entry)
            }
        }

        private fun drawReference(canvas: Canvas) {
            // Called after the real painter has drawn with shared grain. Sample that shader
            // at the entry CTM in one layer, independently of the painter's matrix/tiling.
            referencePaint.shader = checkNotNull(NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND))
            val layer = canvas.saveLayer(0f, 0f, WIDTH.toFloat(), HEIGHT.toFloat(), null)
            try {
                // Reference ink is uniform over the blank selected band being compared.
                canvas.drawRect(0f, 0f, WIDTH.toFloat(), HEIGHT.toFloat(), ink)
                canvas.drawRect(0f, 0f, WIDTH.toFloat(), HEIGHT.toFloat(), referencePaint)
            } finally {
                canvas.restoreToCount(layer)
            }
        }

        fun sample(activity: ReaderTestActivity): Stamp? {
            val decor = activity.window.decorView
            if (!isAttachedToWindow || !isShown || !hasWindowFocus() || !isHardwareAccelerated ||
                isLayoutRequested || decor.isLayoutRequested) return null
            check(rootView === decor) { "SelectionView left the owned activity window" }
            val frame = drawn ?: return null
            if (frame.revision != revision || frame.phase != phase) return null
            if (frame.phase.ink == Ink.GRAIN && !frame.admitted) return null
            val expectedDraw = when (frame.phase.ink) {
                Ink.FLAT -> frame.passes == 1 && !frame.admitted
                Ink.GRAIN -> frame.passes > 1
                Ink.VIEW_REFERENCE -> frame.passes == 0
            }
            check(expectedDraw) {
                "Unexpected hardware ink replay for $frame"
            }

            val visible = Rect()
            check(width == WIDTH && height == HEIGHT && getLocalVisibleRect(visible) &&
                visible == Rect(0, 0, WIDTH, HEIGHT)) { "The entire selection fixture must fit the owned window" }
            val origin = IntArray(2).also(::getLocationInWindow)
            return Stamp(frame.phase, revision, Rect(origin[0], origin[1], origin[0] + WIDTH, origin[1] + HEIGHT))
        }
    }

    private companion object {
        const val WIDTH = 336
        const val HEIGHT = 208
        const val VIEW_X = 3.25f
        const val VIEW_Y = 4.375f
        const val VIEW_SCALE = 1.125f
        const val STRIPE = 24f
        const val PHASE_TOLERANCE = 1
        const val PAPER_TOLERANCE = 2
        const val SELECTION_INK = 0x553f51b5 // Reader's rendered-label selection ink.
        val PLAIN_PAPER = 0xfff0f3f9.toInt()
        val PAPER_DARK = 0xffabc3d8.toInt()
        val PAPER_LIGHT = 0xffcddaea.toInt()
        val DOCUMENT_TEXT = 0xff0c121a.toInt()
        val CHANNELS = listOf(0, 8, 16)

        fun sha256Hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }

        fun paperStripe(stripe: Int) = if (stripe % 2 == 0) PAPER_DARK else PAPER_LIGHT

        fun channel(pixel: Int, shift: Int) = (pixel ushr shift) and 255

        fun residual(shots: PaperShots, x: Int, y: Int, shift: Int) =
            channel(shots.grain[x, y], shift) - channel(shots.flat[x, y], shift)

        fun residualDistance(a: PaperShots, ax: Int, ay: Int, b: PaperShots, bx: Int, by: Int) =
            CHANNELS.maxOf { abs(residual(a, ax, ay, it) - residual(b, bx, by, it)) }

        fun distance(a: Int, b: Int) = CHANNELS.maxOf { abs(channel(a, it) - channel(b, it)) }

        fun assertColorNear(message: String, expected: Int, actual: Int) {
            assertTrue("$message expected=${expected.toUInt().toString(16)} actual=${actual.toUInt().toString(16)}",
                Color.alpha(actual) == 255 && distance(expected, actual) <= 2)
        }
    }
}
