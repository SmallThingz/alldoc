package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import androidx.core.view.children
import androidx.core.view.doOnLayout
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.core.MarkdownDiagram
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import smallthingz.ui.components.NativeGrainPreset
import smallthingz.ui.components.NativeMaterialButtonView
import smallthingz.ui.controls.ControlStyle
import smallthingz.ui.controls.textSurfaceRange
import smallthingz.ui.graphics.NoiseDrawable
import smallthingz.ui.graphics.NoiseTexture
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

class NativeMarkdownRetryOutlineTest {
    @Test fun retryOutlinesUseAppGrainAcrossDocumentPaperChanges() {
        awaitGrain()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            launchReaderTestActivity().use { scenario ->
                for ((engine, label) in listOf("mermaid" to "Retry diagram", "math" to "Retry math")) {
                    val source = if (engine == "math") "x + y" else "graph TD; A-->B"
                    val diagram = MarkdownDiagram(0, source.length, engine, source)
                    val failureLaidOut = CountDownLatch(1)
                    val retryAttempt = CountDownLatch(1)
                    val attempts = AtomicInteger()
                    lateinit var row: NativeMarkdownDiagramRow
                    fun retry() = row.children.filterIsInstance<NativeMaterialButtonView>()
                        .single { it.label.getText() == label }
                    fun bindPaper(settings: ThemeSettings) {
                        val document = DocumentColors.palette(settings)
                        row.bindDocumentUnderlay(textSurfaceRange(document.background))
                        row.bind(1, diagram, false, false, 1f, document.foreground, document.background,
                            true, settings, onToggle = {}, onReady = { retry().doOnLayout { failureLaidOut.countDown() } })
                    }
                    scenario.onActivity { activity ->
                        row = NativeMarkdownDiagramRow(activity, scope, HorizontalScrollView(activity)) { _, _, _, _ ->
                            if (attempts.incrementAndGet() == 2) retryAttempt.countDown()
                            throw IOException("Controlled retryable $engine failure")
                        }
                        val root = FrameLayout(activity).apply {
                            addView(row, FrameLayout.LayoutParams(-1, -2))
                        }
                        activity.setContentView(root)
                        bindPaper(ThemeSettings(ReadingMode.ORIGINAL))
                    }
                    try {
                        assertTrue("$label reached a laid-out retryable failure", failureLaidOut.await(5, TimeUnit.SECONDS))
                        scenario.onActivity { activity ->
                            val view = retry()
                            assertTrue(view.isShown && view.isEnabled)
                            val appearance = AppAppearance(AppTheme.DARK, paper = true)
                            val app = NativeControlStyle(NativeReaderTheme.palette(activity, appearance)).palette
                                .copy(outline = Color.argb(176, 112, 128, 144))
                            row.applyAppPalette(app)
                            val outline = requireNotNull(view.foreground)
                            val original = ControlStyle(activity, app).shape(Color.TRANSPARENT, 12, app.outline)
                            val plain = outlinePixels(view, original)
                            val grained = outlinePixels(view)
                            assertEquals(0, Color.alpha(plain[(view.height / 2) * view.width + view.width / 2]))
                            assertEquals(0, Color.alpha(plain.first()))
                            val changedStroke = mutableSetOf<Int>()
                            for (i in plain.indices) {
                                val alpha = Color.alpha(plain[i])
                                assertTrue(abs(alpha - Color.alpha(grained[i])) <= 1)
                                if (alpha == 0) assertEquals(plain[i], grained[i])
                                if (alpha == 176 && plain[i] != grained[i]) changedStroke += grained[i]
                            }
                            assertTrue("The app grains the original translucent stroke", changedStroke.size > 1)

                            bindPaper(ThemeSettings(ReadingMode.ADAPTIVE_LIGHT, paper = true, paperRoughness = 100))
                            assertSame(view, retry())
                            assertSame(outline, view.foreground)
                            assertArrayEquals("Document paper leaves the command outline intact", grained, outlinePixels(view))

                            val appWithoutPaper = NativeControlStyle(
                                NativeReaderTheme.palette(activity, appearance.copy(paper = false))).palette
                            row.applyAppPalette(appWithoutPaper.copy(outline = app.outline))
                            assertArrayEquals("App paper also leaves the foreground policy intact", grained, outlinePixels(view))

                            row.applyAppPalette(app.copy(surfacePreset = NativeGrainPreset(1f, 0f)))
                            assertArrayEquals("Background-only grain returns the exact original stroke", plain, outlinePixels(view))
                            row.applyAppPalette(app)
                            assertArrayEquals(grained, outlinePixels(view))
                            assertEquals("Paint changes did not restart rendering", 1, attempts.get())
                            assertTrue(view.performClick())
                        }
                        assertTrue("$label still starts an explicit retry", retryAttempt.await(5, TimeUnit.SECONDS))
                        assertEquals(2, attempts.get())
                    } finally {
                        scenario.onActivity { row.release() }
                    }
                }
            }
        } finally {
            scope.cancel()
        }
    }

    private fun outlinePixels(view: NativeMaterialButtonView, original: Drawable? = null): IntArray {
        val width = view.width
        val height = view.height
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            view.draw(canvas) // Let View assign the installed foreground's bounds.
            val foreground = requireNotNull(view.foreground)
            original?.setBounds(foreground.bounds)
            bitmap.eraseColor(Color.TRANSPARENT)
            (original ?: foreground).draw(canvas)
            return IntArray(width * height).also { bitmap.getPixels(it, 0, width, 0, 0, width, height) }
        } finally {
            bitmap.recycle()
        }
    }

    private fun awaitGrain() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val ready = CountDownLatch(1)
        val callback = object : Drawable.Callback {
            override fun invalidateDrawable(who: Drawable) {
                if (NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND) != null) ready.countDown()
            }
            override fun scheduleDrawable(who: Drawable, what: Runnable, at: Long) = Unit
            override fun unscheduleDrawable(who: Drawable, what: Runnable) = Unit
        }
        lateinit var observer: NoiseDrawable
        instrumentation.runOnMainSync {
            observer = NoiseDrawable().apply { this.callback = callback }
            callback.invalidateDrawable(observer)
        }
        try {
            assertTrue("Shared grain is ready for the pixel comparison", ready.await(5, TimeUnit.SECONDS))
        } finally {
            instrumentation.runOnMainSync {
                if (observer.callback === callback) observer.callback = null
            }
        }
    }
}
