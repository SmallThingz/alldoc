package smallthingz.ui.alldoc

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeColorScheme
import smallthingz.ui.components.NativeForegroundGrain
import smallthingz.ui.components.NativeGrainPreset
import smallthingz.ui.graphics.NoiseDrawable
import smallthingz.ui.graphics.NoiseTexture

@RunWith(AndroidJUnit4::class)
class AllDocSelectionHandlePainterTest {
    @Test fun selectedRichTextDrawsOnceAndGrainStaysInsideItsNativeSelectionCoverage() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val owner = View(context)
            val palette = NativeColorScheme.fallback(false).pageControls.copy(
                surfacePreset = NativeGrainPreset(backgroundGrain = 0f, foregroundGrain = 1f))
            var prepared = 0
            var textures = 0
            val texture = object : AllDocSelectionHandlePainter.OverlayTexture {
                override fun prepare(owner: View, intensity: Float): Boolean { prepared++; return true }
                override fun draw(canvas: Canvas, bounds: RectF) {
                    textures++
                    val paint = Paint().apply {
                        color = 0x40808080
                        xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
                    }
                    for (x in 0 until 64 step 8) canvas.drawRect(x.toFloat(), 0f, x + 4f, 64f, paint)
                }
            }
            val painter = AllDocSelectionHandlePainter { texture }.apply { bind(palette) }
            val selected = Path().apply { addRect(16f, 8f, 48f, 48f, Path.Direction.CW) }
            fun content(canvas: Canvas) {
                canvas.drawRect(8f, 8f, 56f, 48f, Paint().apply { color = 0x8090c0d0.toInt() })
                canvas.drawRect(20f, 16f, 28f, 40f, Paint().apply { color = Color.BLACK })
                canvas.drawRect(8f, 52f, 56f, 60f, Paint().apply { color = Color.RED })
            }
            val flat = pixels(::content)
            var calls = 0
            val grained = pixels { canvas -> painter.drawSelectedText(canvas, owner, selected) { calls++; content(canvas) } }
            assertEquals("Never replay document drawing callbacks", 1, calls)
            assertEquals(1, prepared); assertEquals(1, textures)
            assertTrue(flat.indices.any { flat[it] != grained[it] })
            for (i in flat.indices) {
                assertEquals("Preserve native content alpha", Color.alpha(flat[i]), Color.alpha(grained[i]))
                if (i % 64 !in 16 until 48 || i / 64 !in 8 until 48)
                    assertEquals("No grain outside the selected range", flat[i], grained[i])
            }
            painter.bind(palette.copy(surfacePreset = NativeGrainPreset(backgroundGrain = 1f, foregroundGrain = 1f)))
            assertArrayEquals("Backdrop grain is independent", grained,
                pixels { canvas -> painter.drawSelectedText(canvas, owner, selected) { content(canvas) } })
            painter.bind(palette.copy(surfacePreset = null))
            calls = 0
            assertArrayEquals("Flat mode restores the native draw", flat,
                pixels { canvas -> painter.drawSelectedText(canvas, owner, selected) { calls++; content(canvas) } })
            assertEquals(1, calls)
        }
    }

    @Test fun selectedTextPendingAndUnsupportedFramesKeepOneNativeDraw() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val owner = View(context)
            val palette = NativeColorScheme.fallback(false).pageControls.copy(
                surfacePreset = NativeGrainPreset(backgroundGrain = 0f, foregroundGrain = 1f))
            var ready = false
            var textures = 0
            val painter = AllDocSelectionHandlePainter {
                object : AllDocSelectionHandlePainter.OverlayTexture {
                    override fun prepare(owner: View, intensity: Float) = ready
                    override fun draw(canvas: Canvas, bounds: RectF) { textures++ }
                }
            }.apply { bind(palette) }
            val range = Path().apply { addRect(8f, 8f, 56f, 56f, Path.Direction.CW) }
            for (unsupported in listOf(false, true)) {
                ready = unsupported
                var calls = 0
                fun frame(grain: Boolean) = pixels { canvas ->
                    if (unsupported) canvas.skew(.1f, 0f)
                    fun draw() { calls++; canvas.drawColor(Color.RED) }
                    if (grain) painter.drawSelectedText(canvas, owner, range, ::draw) else draw()
                }
                val flat = frame(false)
                calls = 0
                assertArrayEquals(flat, frame(true))
                assertEquals(1, calls)
            }
            assertEquals(0, textures)
        }
    }

    @Test fun grainPreservesEveryArtworkAlphaAndTransparentCorner() = withShader { context ->
        val owner = View(context)
        val palette = NativeColorScheme.fallback(false).pageControls.copy(
            surfacePreset = NativeGrainPreset(backgroundGrain = 0f, foregroundGrain = 1f))
        val artwork = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xff808080.toInt())
            setBounds(8, 8, 56, 56)
        }
        val painter = AllDocSelectionHandlePainter()
        val flat = pixels { artwork.draw(it) }
        painter.bind(palette)
        val noisy = pixels { painter.drawArtwork(it, owner, artwork) }
        assertTrue("Shared grain must reach opaque artwork", flat.indices.any { flat[it] != noisy[it] })
        for (index in flat.indices) {
            assertEquals("Artwork alpha changed at $index", Color.alpha(flat[index]), Color.alpha(noisy[index]))
            if (Color.alpha(flat[index]) == 0) assertEquals(0, noisy[index])
        }
        painter.bind(palette.copy(surfacePreset = null))
        assertArrayEquals("Disabling the app preset restores the exact artwork", flat,
            pixels { painter.drawArtwork(it, owner, artwork) })

        // Check the common icon path on transparent and opaque backing, using half-alpha ink.
        val glyphGrain = NativeForegroundGrain().apply { bind(palette) }
        artwork.shape = GradientDrawable.RECTANGLE
        artwork.alpha = 128
        for (backing in listOf(0, 0xff402060.toInt())) {
            fun draw(layer: (Canvas) -> Unit) = pixels { canvas ->
                canvas.drawColor(backing)
                layer(canvas)
            }
            val plain = draw(artwork::draw)
            val textured = draw { glyphGrain.drawArtwork(it, owner, artwork) }
            assertTrue((8 until 56).any { x -> plain[32 * 64 + x] != textured[32 * 64 + x] })
            for (index in plain.indices) {
                assertEquals(Color.alpha(plain[index]), Color.alpha(textured[index]))
                val x = index % 64
                val y = index / 64
                if (x !in 8 until 56 || y !in 8 until 56) assertEquals(plain[index], textured[index])
            }
            glyphGrain.bind(null)
            assertArrayEquals(plain, draw { glyphGrain.drawArtwork(it, owner, artwork) })
            glyphGrain.bind(palette)
        }
    }

    @Test fun artworkGrainPreservesDestinationAlphaAcrossTranslucencyAndTransforms() = withShader { context ->
        val owner = View(context)
        val palette = NativeColorScheme.fallback(false).pageControls.copy(
            surfacePreset = NativeGrainPreset(backgroundGrain = 0f, foregroundGrain = 1f))
        val artwork = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xff808080.toInt())
            setBounds(8, 8, 56, 56)
        }
        val painter = AllDocSelectionHandlePainter()
        for (alpha in listOf(255, 128)) for (background in listOf(0, 0x80402060.toInt(), 0xff402060.toInt())) {
            for (transformed in listOf(false, true)) {
                artwork.alpha = alpha
                fun transform(canvas: Canvas) {
                    if (transformed) {
                        canvas.translate(.25f, .5f)
                        canvas.scale(.75f, .75f, 32f, 32f)
                    }
                }
                fun frame(draw: (Canvas) -> Unit) = pixels { canvas ->
                    canvas.drawColor(background)
                    transform(canvas)
                    draw(canvas)
                }
                val flat = frame { artwork.draw(it) }
                val silhouette = pixels { canvas ->
                    transform(canvas)
                    artwork.draw(canvas)
                }
                painter.bind(palette)
                val noisy = frame { painter.drawArtwork(it, owner, artwork) }
                assertTrue("Textured artwork must still change color", flat.indices.any { flat[it] != noisy[it] })
                for (index in flat.indices) {
                    assertEquals("Destination alpha changed at $index (alpha=$alpha, background=$background, transformed=$transformed)",
                        Color.alpha(flat[index]), Color.alpha(noisy[index]))
                    if (Color.alpha(silhouette[index]) == 0) {
                        assertEquals("Grain escaped artwork at $index", flat[index], noisy[index])
                    }
                }
                painter.bind(palette.copy(surfacePreset = null))
                assertArrayEquals(flat, frame { painter.drawArtwork(it, owner, artwork) })
            }
        }
    }

    @Test fun zeroEffectiveGrainPreservesExactTranslucentArtworkColors() = withShader { context ->
        val owner = View(context)
        val painter = AllDocSelectionHandlePainter()
        val palette = NativeColorScheme.fallback(false).pageControls.copy(
            surfacePreset = NativeGrainPreset(backgroundGrain = 0f, foregroundGrain = .001f))
        val artwork = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xff808080.toInt())
            setBounds(8, 8, 56, 56)
            alpha = 128
        }
        for (background in listOf(0x80402060.toInt(), 0xff402060.toInt())) {
            for (transformed in listOf(false, true)) {
                fun frame(draw: (Canvas) -> Unit) = pixels { canvas ->
                    canvas.drawColor(background)
                    if (transformed) {
                        canvas.translate(.25f, .5f)
                        canvas.scale(.75f, .75f, 32f, 32f)
                    }
                    draw(canvas)
                }
                val flat = frame { artwork.draw(it) }
                painter.bind(palette)
                assertArrayEquals("Positive grain rounding to zero must preserve every color", flat,
                    frame { painter.drawArtwork(it, owner, artwork) })
                painter.bind(palette.copy(surfacePreset = NativeGrainPreset(backgroundGrain = 0f, foregroundGrain = 1f)))
                val noisy = frame { painter.drawArtwork(it, owner, artwork) }
                assertTrue("The retained grain layer must still enable", flat.indices.any { flat[it] != noisy[it] })
                painter.bind(palette)
                assertArrayEquals("Returning to zero-effective grain must restore exact colors", flat,
                    frame { painter.drawArtwork(it, owner, artwork) })
            }
        }
    }

    @Test fun sharedGrainBlendOverrideRestoresDefaultDrawing() = withShader { _ ->
        val grain = NoiseDrawable().apply { setBounds(0, 0, 64, 64) }
        val shape = Path().apply { addRect(0f, 0f, 64f, 64f, Path.Direction.CW) }
        val defaultPath = pixels { grain.drawGrain(it, shape) }
        val defaultDrawable = pixels { grain.draw(it) }
        assertTrue("Default grain must actually draw", defaultPath.any { Color.alpha(it) != 0 })
        val mask = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
        val masked = pixels {
            assertTrue(grain.drawGrain(it, 0f, 0f, 64f, 64f, coverage = 127, blend = mask))
        }
        assertTrue("SRC_IN must respect an empty destination", masked.all { it == 0 })
        // The path overload never sets a blend mode: this catches leakage from the cached paint.
        assertArrayEquals("Override leaked into the default path", defaultPath, pixels { grain.drawGrain(it, shape) })
        assertArrayEquals("Override changed public Drawable drawing", defaultDrawable, pixels { grain.draw(it) })

        val failure = IllegalStateException("intentional drawing failure")
        val throwingCanvas = object : Canvas() {
            override fun drawRect(left: Float, top: Float, right: Float, bottom: Float, paint: Paint) {
                throw failure
            }
        }
        try {
            grain.drawGrain(throwingCanvas, 0f, 0f, 64f, 64f, coverage = 127, blend = mask)
            fail("Expected drawing failure")
        } catch (actual: IllegalStateException) {
            assertSame(failure, actual)
        }
        assertArrayEquals("Failed draw leaked blend or coverage", defaultPath, pixels { grain.drawGrain(it, shape) })
        assertArrayEquals(defaultDrawable, pixels { grain.draw(it) })

        // No global shader reset: null seed deterministically exercises a no-shader skip.
        // This is not a simulation of the asynchronous shared-cache pending state.
        val withoutShader = NoiseDrawable(seed = null)
        val background = pixels { it.drawColor(0x80402060.toInt()) }
        assertArrayEquals(background, pixels {
            it.drawColor(0x80402060.toInt())
            assertFalse(withoutShader.drawGrain(it, 0f, 0f, 64f, 64f, blend = mask))
        })
    }

    @Test fun worksheetRingUsesAppPaletteWithoutDocumentInputs() = withShader { context ->
        val owner = object : View(context) {
            var invalidations = 0
            override fun invalidate() {
                invalidations++
                super.invalidate()
            }
        }
        val painter = AllDocSelectionHandlePainter()
        val flatPalette = NativeColorScheme.fallback(false).pageControls.copy(accent = 0xff3768b0.toInt(), surfacePreset = null)
        painter.bind(flatPalette)
        val flat = pixels { painter.drawRing(it, owner, 32f, 32f, 20f, 8f) }
        assertEquals(flatPalette.accent, flat[32 * 64 + 46])
        val noisyPalette = flatPalette.copy(surfacePreset = NativeGrainPreset(backgroundGrain = 0f, foregroundGrain = 1f))
        painter.bind(noisyPalette)
        val noisy = pixels { painter.drawRing(it, owner, 32f, 32f, 20f, 8f) }
        assertTrue(flat.indices.any { flat[it] != noisy[it] })
        for (index in flat.indices) if (Color.alpha(flat[index]) == 0) assertEquals(0, noisy[index])
        painter.bind(flatPalette)
        assertArrayEquals(flat, pixels { painter.drawRing(it, owner, 32f, 32f, 20f, 8f) })

        val center = 32 * 64 + 32
        val band = 32 * 64 + 46
        for (palette in listOf(flatPalette, noisyPalette)) {
            val initial = palette.copy(accent = Color.BLACK, content = Color.WHITE)
            painter.bind(initial)
            val originalRing = pixels { painter.drawRing(it, owner, 32f, 32f, 20f, 8f) }
            val beforeRingRebind = owner.invalidations
            val recoloredRing = initial.copy(content = 0xffcccccc.toInt())
            painter.bind(recoloredRing)
            assertEquals("Content-only rebind must invalidate before drawing", beforeRingRebind + 1, owner.invalidations)
            val updatedRing = pixels { painter.drawRing(it, owner, 32f, 32f, 20f, 8f) }
            assertNotEquals(originalRing[center], updatedRing[center])
            assertEquals(originalRing[band], updatedRing[band])

            // The fallback drawing path must register its owner without a preceding ring draw.
            val dotPainter = AllDocSelectionHandlePainter()
            dotPainter.bind(initial)
            val originalDot = pixels { dotPainter.drawDot(it, owner, 32f, 32f, 8f) }
            val beforeDotRebind = owner.invalidations
            dotPainter.bind(initial.copy(accent = Color.RED))
            assertEquals("Accent-only rebind must invalidate before drawing", beforeDotRebind + 1, owner.invalidations)
            val updatedDot = pixels { dotPainter.drawDot(it, owner, 32f, 32f, 8f) }
            assertNotEquals(originalDot[center], updatedDot[center])
        }
    }

    @Test fun worksheetSelectionGrainsFillAndBothBordersIndependentlyOfPagePaper() = withShader { context ->
        val owner = View(context)
        val painter = AllDocSelectionHandlePainter()
        val palette = NativeColorScheme.fallback(false).pageControls
        val range = RectF(12f, 12f, 52f, 52f)
        val pane = Rect(20, 8, 60, 46)
        val paperColor = 0xffb0b0b0.toInt()
        val selectionColor = 0xff536d89.toInt()
        val bands = listOf(
            "fill" to (22 until 40).flatMap { y -> (24 until 44).map { x -> y * 64 + x } },
            "selection edge" to (10 until 14).flatMap { y -> (24 until 44).map { x -> y * 64 + x } },
            "inner contrast rim" to (14 until 16).flatMap { y -> (24 until 44).map { x -> y * 64 + x } },
        )
        var solidFlat: IntArray? = null
        var solidNoisy: IntArray? = null
        for (pagePaper in listOf(false, true)) {
            // A controlled document underlay, independent of the shared UI grain shader.
            // This painter-level fixture does not pretend to toggle the app's document model.
            val paper = IntArray(64 * 64) { index ->
                val shade = if (pagePaper) 168 + (index % 64 * 5 + index / 64 * 3) % 17 else 176
                Color.rgb(shade, shade, shade)
            }
            val backing = Bitmap.createBitmap(paper, 64, 64, Bitmap.Config.ARGB_8888)
            try {
                fun frame() = pixels { canvas ->
                    canvas.drawBitmap(backing, 0f, 0f, null)
                    canvas.clipRect(pane)
                    painter.drawRangeSelection(canvas, owner, range, 2f, paperColor, selectionColor)
                }
                painter.bind(palette.copy(surfacePreset = NativeGrainPreset(0f, 0f)))
                val flat = frame()
                painter.bind(palette.copy(surfacePreset = NativeGrainPreset(0f, 1f)))
                val noisy = frame()
                for ((name, indices) in bands) {
                    assertTrue("$name must gain texture with pagePaper=$pagePaper",
                        indices.count { flat[it] != noisy[it] } >= 4)
                    val residual = indices.map { Color.red(noisy[it]) - Color.red(flat[it]) }
                    assertTrue("$name must gain spatial grain, not just a solid tint", residual.distinct().size > 1)
                }
                for (index in paper.indices) {
                    if (!pane.contains(index % 64, index / 64)) {
                        assertEquals("Flat selection escaped the pane", paper[index], flat[index])
                        assertEquals("Grain escaped the pane", paper[index], noisy[index])
                    }
                }
                if (pagePaper) {
                    val priorFlat = checkNotNull(solidFlat)
                    val priorNoisy = checkNotNull(solidNoisy)
                    assertNotEquals("The paper fixture must actually change", priorFlat[0], flat[0])
                    for ((name, indices) in bands) for (index in indices) {
                        if (name != "fill") {
                            assertEquals("Opaque $name must not depend on page paper", priorNoisy[index], noisy[index])
                        } else for (channel in listOf<(Int) -> Int>(Color::red, Color::green, Color::blue)) {
                            val before = channel(priorNoisy[index]) - channel(priorFlat[index])
                            val after = channel(noisy[index]) - channel(flat[index])
                            assertTrue("Fill grain changed with page paper at $index",
                                kotlin.math.abs(before - after) <= 2) // Two independent 8-bit blends may round.
                        }
                    }
                } else { solidFlat = flat; solidNoisy = noisy }
                painter.bind(palette.copy(surfacePreset = NativeGrainPreset(1f, 1f)))
                assertArrayEquals("Background grain cannot change foreground texture", noisy, frame())
                // Disabling only foreground grain restores the same paper-backed native drawing.
                painter.bind(palette.copy(surfacePreset = NativeGrainPreset(1f, 0f)))
                assertArrayEquals("Background grain cannot enable foreground texture", flat, frame())
                painter.bind(palette.copy(surfacePreset = null))
                assertArrayEquals("Removing the preset restores the exact frame", flat, frame())
            } finally { backing.recycle() }
        }
    }

    @Test fun worksheetSelectionPreservesNativeGeometryClippingAndDisabledGrainPixels() = withShader { context ->
        val owner = View(context)
        val painter = AllDocSelectionHandlePainter()
        val palette = NativeColorScheme.fallback(false).pageControls
        val range = RectF(12.25f, 12.5f, 51.75f, 52.25f)
        val originalRange = RectF(range)
        val paperColor = 0xffb0b0b0.toInt()
        val selectionColor = 0xff536d89.toInt()
        for (density in listOf(1f, 1.25f, 2f)) {
            for (pane in listOf(Rect(0, 0, 64, 64), Rect(20, 8, 60, 46))) {
                fun frame(draw: (Canvas) -> Unit) = pixels { canvas ->
                    canvas.clipRect(pane)
                    val clip = canvas.clipBounds
                    val saves = canvas.saveCount
                    draw(canvas)
                    assertEquals("Painter leaked a clip", clip, canvas.clipBounds)
                    assertEquals("Painter leaked a canvas save", saves, canvas.saveCount)
                    assertEquals("Painter mutated the selection geometry", originalRange, range)
                }
                // Independent reference: the previous native rectangles, without shared grain helpers.
                val native = frame { drawNativeWorksheetSelection(it, range, density, paperColor, selectionColor) }
                for (intensity in listOf(0f, 1f, 0f)) {
                    painter.bind(palette.copy(surfacePreset = NativeGrainPreset(0f, intensity)))
                    val actual = frame { painter.drawRangeSelection(it, owner, range, density, paperColor, selectionColor) }
                    if (intensity == 0f) {
                        assertArrayEquals("Disabled grain must exactly match native drawing (density=$density, pane=$pane)",
                            native, actual)
                    } else for (index in native.indices) {
                        assertEquals("Selection alpha/geometry changed at $index (density=$density, pane=$pane)",
                            Color.alpha(native[index]), Color.alpha(actual[index]))
                        if (Color.alpha(native[index]) == 0) assertEquals("Paint escaped the native silhouette", 0, actual[index])
                    }
                }
            }
        }
    }

    @Test fun readerOverlayGrainStaysAtViewScaleThroughDocumentTransforms() = withShader { context ->
        val owner = View(context)
        val painter = AllDocSelectionHandlePainter()
        val base = NativeColorScheme.fallback(false).pageControls
        val flat = base.copy(surfacePreset = NativeGrainPreset(1f, 0f))
        val noisy = base.copy(surfacePreset = NativeGrainPreset(0f, 1f))
        val referenceGrain = NativeForegroundGrain().apply { bind(noisy) }
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x553f74d8 }
        val winding = Path().apply {
            addRect(-.4f, -.3f, .25f, .2f, Path.Direction.CW)
            addRect(-.1f, -.1f, .4f, .3f, Path.Direction.CW)
        }
        val originalPath = winding.approximate(.0001f)
        val localBounds = RectF().also { winding.computeBounds(it, true) }
        val viewClip = Rect(6, 7, 58, 57)
        fun Canvas.viewCoordinates() {
            clipRect(viewClip)
            // A parent/View origin is retained; only the document transform must leave grain fixed.
            translate(1.25f, -.75f)
        }
        val viewGrainReference = pixels { canvas ->
            canvas.viewCoordinates()
            // Shared isolated-ink reference; no draw onto the final backdrop before masking.
            referenceGrain.drawFilledRectArtwork(canvas, owner, -8f, -8f, 72f, 72f, ink)
        }
        for (angle in listOf(0f, 90f, 180f, 270f, 37f)) {
            for (scale in listOf(24f to 31f, 64f to 48f, 127f to 83f)) {
                val transform = Matrix().apply {
                    setTranslate(31.25f, 32.75f)
                    preRotate(angle)
                    preScale(scale.first, scale.second)
                }
                val area = RectF(localBounds).also { transform.mapRect(it) }
                val priorArea = RectF(area)
                fun native(canvas: Canvas) {
                    canvas.translate(31.25f, 32.75f)
                    canvas.rotate(angle)
                    canvas.scale(scale.first, scale.second)
                    // Represents the existing cropped page/viewport, not an invented highlight clip.
                    canvas.clipRect(-.35f, -.28f, .38f, .26f)
                    canvas.drawPath(winding, ink)
                }
                fun frame(usePainter: Boolean) = pixels { canvas ->
                    canvas.viewCoordinates()
                    val save = canvas.saveCount
                    val clip = Rect().also { canvas.getClipBounds(it) }
                    @Suppress("DEPRECATION") val matrix = Matrix(canvas.matrix)
                    if (usePainter) painter.drawOverlay(canvas, owner, { area }, ::native)
                    else {
                        val saved = canvas.save()
                        try { native(canvas) } finally { canvas.restoreToCount(saved) }
                    }
                    assertEquals(save, canvas.saveCount)
                    assertEquals(clip, Rect().also { canvas.getClipBounds(it) })
                    @Suppress("DEPRECATION") val after = canvas.matrix
                    assertTrue(matrix == after)
                }
                val baseline = frame(false)
                painter.bind(flat)
                assertArrayEquals("Zero grain must retain native transformed pixels", baseline, frame(true))
                painter.bind(noisy)
                val textured = frame(true)
                val interior = baseline.indices.filter { i ->
                    i % 64 in 2..61 && i / 64 in 2..61 &&
                        listOf(i, i - 1, i + 1, i - 64, i + 64).all { Color.alpha(baseline[it]) == ink.alpha }
                }
                assertTrue("Fixture must expose a nonempty solid highlight interior", interior.size > 20)
                assertTrue("Ready grain must change multiple pixels", interior.count { textured[it] != baseline[it] } > 8)
                for (i in interior) assertEquals("View-space grain phase/scale at $i, rotation=$angle, scale=$scale",
                    viewGrainReference[i], textured[i])
                for (i in baseline.indices) {
                    assertEquals("Native winding/clip coverage at $i", Color.alpha(baseline[i]), Color.alpha(textured[i]))
                    if (Color.alpha(baseline[i]) == 0) assertEquals(baseline[i], textured[i])
                }
                painter.bind(flat)
                assertArrayEquals(baseline, frame(true))
                assertEquals(priorArea, area)
                assertEquals(0x553f74d8, ink.color)
                assertEquals(Paint.Style.FILL, ink.style)
            }
        }
        assertArrayEquals(originalPath, winding.approximate(.0001f), 0f)
    }

    @Test fun readerOverlayRetainsFindCompositionAndPagePaperIndependence() = withShader { context ->
        val owner = View(context)
        val painter = AllDocSelectionHandlePainter()
        val base = NativeColorScheme.fallback(false).pageControls
        val ink = Paint().apply { color = 0x66ffc107 }
        val area = RectF(12f, 12f, 52f, 52f)
        val region = (27 until 36).flatMap { y -> (27 until 36).map { x -> y * 64 + x } }
        fun native(canvas: Canvas) {
            canvas.translate(12f, 12f)
            canvas.scale(40f, 40f)
            // Find retains per-box source-over composition, unlike a winding selection path.
            canvas.drawRect(0f, 0f, .75f, .75f, ink)
            canvas.drawRect(.25f, .25f, 1f, 1f, ink)
        }
        fun frame(usePainter: Boolean, paper: IntArray? = null) = pixels { canvas ->
            paper?.let {
                val backing = Bitmap.createBitmap(it, 64, 64, Bitmap.Config.ARGB_8888)
                try { canvas.drawBitmap(backing, 0f, 0f, null) } finally { backing.recycle() }
            }
            canvas.clipRect(8, 9, 49, 50)
            if (usePainter) painter.drawOverlay(canvas, owner, { area }, ::native)
            else {
                val saved = canvas.save()
                try { native(canvas) } finally { canvas.restoreToCount(saved) }
            }
        }
        val baseline = frame(false)
        assertTrue("Native reference must actually exercise two overlapping Find fills",
            Color.alpha(baseline[30 * 64 + 30]) > Color.alpha(baseline[16 * 64 + 16]))
        painter.bind(base.copy(surfacePreset = NativeGrainPreset(0f, 1f)))
        val textured = frame(true)
        for (i in baseline.indices) {
            assertEquals(Color.alpha(baseline[i]), Color.alpha(textured[i]))
            if (Color.alpha(baseline[i]) == 0) assertEquals(baseline[i], textured[i])
        }
        for (pagePaper in listOf(false, true)) {
            val paper = IntArray(4096) { i ->
                val v = if (pagePaper) 160 + (i % 64 * 5 + i / 64 * 3) % 19 else 170
                Color.rgb(v, v, v)
            }
            val flat = frame(false, paper)
            painter.bind(base.copy(surfacePreset = NativeGrainPreset(0f, 1f)))
            val noisy = frame(true, paper)
            val residual = region.map { Color.blue(noisy[it]) - Color.blue(flat[it]) }
            assertTrue(residual.toSet().size > 1)
            for (i in baseline.indices) if (Color.alpha(baseline[i]) == 0)
                assertEquals("Paper outside the highlight is unchanged", flat[i], noisy[i])
            painter.bind(base.copy(surfacePreset = NativeGrainPreset(1f, 1f)))
            assertArrayEquals(noisy, frame(true, paper))
            painter.bind(base.copy(surfacePreset = NativeGrainPreset(1f, 0f)))
            assertArrayEquals(flat, frame(true, paper))
            painter.bind(base.copy(surfacePreset = null))
            assertArrayEquals(flat, frame(true, paper))
        }
    }

    @Test fun readerOverlayFailureRestoresCanvasAndDoesNotRetainItsCallback() = withShader { context ->
        val owner = View(context)
        val painter = AllDocSelectionHandlePainter().apply {
            bind(NativeColorScheme.fallback(false).pageControls.copy(surfacePreset = NativeGrainPreset(0f, 1f)))
        }
        pixels { canvas ->
            canvas.translate(.25f, .75f)
            canvas.clipRect(3, 4, 60, 59)
            val save = canvas.saveCount
            val clip = Rect().also { canvas.getClipBounds(it) }
            @Suppress("DEPRECATION") val matrix = Matrix(canvas.matrix)
            val failure = IllegalStateException("owned isolated-layer draw failure")
            var callbackSaveCount = 0
            try {
                painter.drawOverlay(canvas, owner, { RectF(8f, 8f, 56f, 56f) }) {
                    callbackSaveCount = it.saveCount
                    it.rotate(37f); it.scale(90f, 20f); it.clipRect(0f, 0f, .5f, .5f)
                    throw failure
                }
                fail("Expected original draw failure")
            } catch (caught: IllegalStateException) { assertSame(failure, caught) }
            assertTrue("Failure exercised an active tile clip, layer and native transform save", callbackSaveCount >= save + 3)
            assertEquals(save, canvas.saveCount)
            assertEquals(clip, Rect().also { canvas.getClipBounds(it) })
            @Suppress("DEPRECATION") val after = canvas.matrix
            assertTrue(matrix == after)
            var draws = 0
            painter.drawOverlay(canvas, owner, { RectF(8f, 8f, 20f, 20f) }) {
                draws++
                it.drawRect(8f, 8f, 20f, 20f, Paint().apply { color = Color.GRAY })
            }
            assertTrue("A fresh small overlay paints exactly once after the layer exception", draws == 1)
        }
    }

    @Test fun readerOverlayRetainsBlackWhiteBackdropTransmission() = withShader { context ->
        val owner = View(context)
        val painter = AllDocSelectionHandlePainter()
        val base = NativeColorScheme.fallback(false).pageControls
        val ink = Paint(Paint.ANTI_ALIAS_FLAG)
        val area = RectF(8f, 8f, 56f, 56f)
        for (color in intArrayOf(0x333f74d8, 0x553f51b5, 0x553f74d8, 0x66ffc107)) {
            ink.color = color
            for (overlap in listOf(false, true)) {
                fun native(canvas: Canvas) {
                    canvas.drawRect(8f, 8f, 48f, 48f, ink)
                    if (overlap) canvas.drawRect(24f, 24f, 56f, 56f, ink)
                }
                fun frame(background: Int, enabled: Boolean) = pixels { canvas ->
                    canvas.drawColor(background)
                    painter.bind(base.copy(surfacePreset = NativeGrainPreset(0f, if (enabled) 1f else 0f)))
                    painter.drawOverlay(canvas, owner, { area }, ::native)
                }
                val flatBlack = frame(Color.BLACK, false)
                val flatWhite = frame(Color.WHITE, false)
                val noisyBlack = frame(Color.BLACK, true)
                val noisyWhite = frame(Color.WHITE, true)
                for (roi in listOf(12..20, 28..40)) {
                    val interior = roi.flatMap { y -> roi.map { x -> y * 64 + x } }
                    assertTrue("Ready grain must be visible for color=$color overlap=$overlap",
                        interior.any { noisyBlack[it] != flatBlack[it] })
                    for (i in interior) for (shift in listOf(0, 8, 16)) {
                        fun channel(c: Int) = c ushr shift and 255
                        val nativeTransmission = channel(flatWhite[i]) - channel(flatBlack[i])
                        val actualTransmission = channel(noisyWhite[i]) - channel(noisyBlack[i])
                        // Independent backdrop subtraction removes unknown grained ink RGB.
                        // One unit allows 8-bit source-over rounding, not extra paper masking.
                        assertTrue("Paper contribution changed at $i channel=$shift color=$color overlap=$overlap",
                            kotlin.math.abs(nativeTransmission - actualTransmission) <= 1)
                    }
                }
            }
        }
    }

    @Test fun readerOverlayPendingReadinessDrawsNativeOnceWithoutBoundsOrLayers() = withShader { context ->
        val owner = object : View(context) {
            var invalidations = 0
            override fun invalidate() { invalidations++; super.invalidate() }
        }
        val shared = AllDocSelectionHandlePainter.SharedOverlayTexture()
        var ready = false
        var preparedOwner: View? = null
        var textureDraws = 0
        val painter = AllDocSelectionHandlePainter {
            object : AllDocSelectionHandlePainter.OverlayTexture {
                override fun prepare(owner: View, intensity: Float): Boolean {
                    preparedOwner = owner
                    return ready && shared.prepare(owner, intensity)
                }
                override fun draw(canvas: Canvas, bounds: RectF) {
                    textureDraws++
                    shared.draw(canvas, bounds)
                }
            }
        }
        val base = NativeColorScheme.fallback(false).pageControls
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x553f74d8 }
        var nativeDraws = 0
        var resolvedBounds = 0
        var layers = 0
        fun native(canvas: Canvas) {
            nativeDraws++
            canvas.translate(.25f, .75f)
            canvas.clipRect(7f, 8f, 51f, 53f)
            canvas.drawRect(8.3f, 9.2f, 49.8f, 52.4f, ink)
        }
        fun frame(usePainter: Boolean): IntArray {
            val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
            try {
                val canvas = object : Canvas(bitmap) {
                    override fun saveLayer(bounds: RectF?, paint: Paint?): Int {
                        layers++
                        return super.saveLayer(bounds, paint)
                    }
                }
                canvas.drawColor(Color.WHITE)
                if (usePainter) painter.drawOverlay(canvas, owner, {
                    resolvedBounds++; RectF(7f, 8f, 53f, 55f)
                }, ::native) else native(canvas)
                return IntArray(4096).also { bitmap.getPixels(it, 0, 64, 0, 0, 64, 64) }
            } finally { bitmap.recycle() }
        }
        val baseline = frame(false)
        nativeDraws = 0
        painter.bind(base.copy(surfacePreset = NativeGrainPreset(1f, 1f)))
        assertArrayEquals(baseline, frame(true))
        assertEquals(1, nativeDraws)
        assertEquals(0, resolvedBounds)
        assertEquals(0, layers)
        assertEquals(0, textureDraws)
        assertSame(owner, preparedOwner)
        // Publish readiness only on this test adapter; no shared shader reset/global switch.
        val invalidations = owner.invalidations
        ready = true
        preparedOwner!!.invalidate()
        assertTrue(owner.invalidations > invalidations)
        nativeDraws = 0
        val textured = frame(true)
        assertEquals(1, nativeDraws)
        assertEquals(1, resolvedBounds)
        assertEquals(1, layers)
        assertEquals(1, textureDraws)
        assertTrue(textured.indices.any { textured[it] != baseline[it] })
        painter.bind(base.copy(surfacePreset = NativeGrainPreset(1f, 0f)))
        nativeDraws = 0; resolvedBounds = 0; layers = 0; textureDraws = 0
        assertArrayEquals(baseline, frame(true))
        assertEquals(1, nativeDraws)
        assertEquals(0, resolvedBounds)
        assertEquals(0, layers)
        assertEquals(0, textureDraws)
    }

    @Test fun readerOverlayTilesLargeInkWithoutSeamsOrUnboundedLayers() = withShader { context ->
        val owner = View(context)
        val painter = AllDocSelectionHandlePainter()
        val noisy = NativeColorScheme.fallback(false).pageControls.copy(surfacePreset = NativeGrainPreset(0f, 1f))
        val reference = NativeForegroundGrain().apply { bind(noisy) }
        val ink = Paint().apply { color = 0x553f74d8 }
        val area = RectF(-8f, -8f, 648f, 392f)
        var layers = 0
        var callbacks = 0
        fun frame(tiled: Boolean, background: Int): IntArray {
            val bitmap = Bitmap.createBitmap(640, 384, Bitmap.Config.ARGB_8888)
            try {
                val canvas = object : Canvas(bitmap) {
                    override fun saveLayer(bounds: RectF?, paint: Paint?): Int {
                        if (tiled) {
                            val mapped = RectF(checkNotNull(bounds))
                            @Suppress("DEPRECATION") val parent = matrix
                            parent.mapRect(mapped)
                            val w = kotlin.math.ceil(mapped.right) - kotlin.math.floor(mapped.left)
                            val h = kotlin.math.ceil(mapped.bottom) - kotlin.math.floor(mapped.top)
                            assertTrue(w <= 256f && h <= 256f && w * h <= 65_536f)
                            layers++
                        }
                        return super.saveLayer(bounds, paint)
                    }
                }
                canvas.drawColor(background)
                // Tile boundaries must also work at a fractional parent/View origin.
                canvas.translate(.25f, .75f)
                if (tiled) painter.drawOverlay(canvas, owner, { area }) {
                    callbacks++
                    it.drawRect(-8f, -8f, 648f, 392f, ink)
                } else reference.drawFilledRectArtwork(canvas, owner, -8f, -8f, 648f, 392f, ink)
                return IntArray(640 * 384).also { bitmap.getPixels(it, 0, 640, 0, 0, 640, 384) }
            } finally { bitmap.recycle() }
        }
        painter.bind(noisy)
        for (paper in listOf(Color.TRANSPARENT, Color.BLACK, Color.WHITE)) {
            layers = 0; callbacks = 0
            assertArrayEquals("Bounded tiles retain phase and source-over, including seams", frame(false, paper), frame(true, paper))
            assertTrue("Multiple layers with finite replay work", layers > 1 && layers <= 512)
            assertEquals(layers, callbacks)
        }
    }

    @Test fun readerOverlayExclusiveCoresRetainStrongTextureAtFractionalSeams() = withShader { context ->
        val owner = View(context)
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x553f74d8 }
        // Deterministic high-contrast sample: a 1/4-coverage error cannot hide in seed quantization.
        val texture = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x80ffffff.toInt()
            xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
        }
        val painter = AllDocSelectionHandlePainter {
            object : AllDocSelectionHandlePainter.OverlayTexture {
                override fun prepare(owner: View, intensity: Float) = true
                override fun draw(canvas: Canvas, bounds: RectF) { canvas.drawRect(bounds, texture) }
            }
        }.apply { bind(NativeColorScheme.fallback(false).pageControls.copy(surfacePreset = NativeGrainPreset(0f, 1f))) }
        val inkBounds = RectF(-100f, -100f, 6000f, 1000f)
        for ((sx, sy) in listOf(1f to 1f, .125f to 1f, 2f to .5f)) {
            var layers = 0
            var callbacks = 0
            fun frame(tiled: Boolean, paper: Int, grain: Boolean = true): IntArray {
                val bitmap = Bitmap.createBitmap(640, 384, Bitmap.Config.ARGB_8888)
                try {
                    val canvas = object : Canvas(bitmap) {
                        override fun saveLayer(bounds: RectF?, paint: Paint?): Int {
                            if (tiled) {
                                val mapped = RectF(checkNotNull(bounds))
                                @Suppress("DEPRECATION") val parent = matrix
                                parent.mapRect(mapped)
                                val w = kotlin.math.ceil(mapped.right) - kotlin.math.floor(mapped.left)
                                val h = kotlin.math.ceil(mapped.bottom) - kotlin.math.floor(mapped.top)
                                assertTrue("Requested layer's sampled pixel footprint", w <= 256f && h <= 256f && w * h <= 65_536f)
                                layers++
                            }
                            return super.saveLayer(bounds, paint)
                        }
                    }
                    canvas.drawColor(paper)
                    canvas.translate(.25f, .75f)
                    canvas.scale(sx, sy)
                    if (tiled) painter.drawOverlay(canvas, owner, { inkBounds }) {
                        callbacks++; it.drawRect(inkBounds, ink)
                    } else {
                        // Independent untiled reference: one original ink layer, padded texture
                        // beyond the full bitmap clip, one final source-over onto the paper.
                        val layer = canvas.saveLayer(null, null)
                        try {
                            canvas.drawRect(inkBounds, ink)
                            if (grain) canvas.drawRect(inkBounds, texture)
                        } finally { canvas.restoreToCount(layer) }
                    }
                    return IntArray(640 * 384).also { bitmap.getPixels(it, 0, 640, 0, 0, 640, 384) }
                } finally { bitmap.recycle() }
            }
            for (paper in listOf(Color.TRANSPARENT, Color.BLACK, Color.WHITE)) {
                layers = 0; callbacks = 0
                val expected = frame(false, paper)
                val flat = frame(false, paper, false)
                val actual = frame(true, paper)
                // Includes the old 256.25 seam and neighbors; signal is required, not assumed.
                for (x in listOf(247, 248, 255, 256, 257, 495, 496, 511, 512)) {
                    val i = 150 * 640 + x
                    assertTrue("Strong probe at $x scale=$sx/$sy",
                        kotlin.math.abs(Color.red(expected[i]) - Color.red(flat[i])) >= 8)
                }
                assertArrayEquals("No tile attenuation or extra alpha at $sx/$sy", expected, actual)
                assertTrue(layers > 1 && layers <= 512)
                assertEquals(layers, callbacks)
            }
        }
    }

    @Test fun readerOverlayDownscaledOuterEdgeRetainsNativeAaAndPaperTransmission() = withShader { context ->
        val owner = View(context)
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x553f74d8 }
        val texture = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x80ffffff.toInt()
            xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
        }
        val painter = AllDocSelectionHandlePainter {
            object : AllDocSelectionHandlePainter.OverlayTexture {
                override fun prepare(owner: View, intensity: Float) = true
                override fun draw(canvas: Canvas, bounds: RectF) { canvas.drawRect(bounds, texture) }
            }
        }
        val base = NativeColorScheme.fallback(false).pageControls
        val bounds = RectF(0f, 3f, 16f, 28f)
        fun frame(mode: Int, paper: Int): IntArray {
            val bitmap = Bitmap.createBitmap(16, 32, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bitmap)
                canvas.drawColor(paper)
                canvas.clipRect(0, 2, 4, 30) // narrow independent device crop before the parent transform
                canvas.translate(.75f, .25f)
                canvas.scale(.125f, 1f)
                if (mode == 0) canvas.drawRect(bounds, ink)
                else {
                    painter.bind(base.copy(surfacePreset = NativeGrainPreset(1f, if (mode == 1) 0f else 1f)))
                    painter.drawOverlay(canvas, owner, { bounds }) { it.drawRect(bounds, ink) }
                }
                return IntArray(16 * 32).also { bitmap.getPixels(it, 0, 16, 0, 0, 16, 32) }
            } finally { bitmap.recycle() }
        }
        val native = frame(0, Color.TRANSPARENT)
        assertTrue("Fixture exposes the quarter-pixel native edge in device column zero", Color.alpha(native[10 * 16]) > 0)
        assertArrayEquals(native, frame(1, Color.TRANSPARENT))
        val textured = frame(2, Color.TRANSPARENT)
        for (i in native.indices) {
            assertEquals("Native coverage including outer AA/crop at $i", Color.alpha(native[i]), Color.alpha(textured[i]))
            if (Color.alpha(native[i]) == 0) assertEquals(native[i], textured[i])
        }
        val black = frame(2, Color.BLACK)
        val white = frame(2, Color.WHITE)
        val nativeBlack = frame(0, Color.BLACK)
        val nativeWhite = frame(0, Color.WHITE)
        assertTrue((4..25).any { black[it * 16] != nativeBlack[it * 16] })
        for (i in native.indices) for (shift in listOf(0, 8, 16)) {
            fun channel(color: Int) = color ushr shift and 255
            val expected = channel(nativeWhite[i]) - channel(nativeBlack[i])
            val actual = channel(white[i]) - channel(black[i])
            assertTrue("AA-edge paper transmission at $i", kotlin.math.abs(actual - expected) <= 1)
        }
    }

    @Test fun readerOverlayUnsupportedParentTransformUsesOneDirectDraw() = withShader { context ->
        val owner = View(context)
        val painter = AllDocSelectionHandlePainter().apply {
            bind(NativeColorScheme.fallback(false).pageControls.copy(surfacePreset = NativeGrainPreset(0f, 1f)))
        }
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x553f74d8 }
        val transforms: List<(Canvas) -> Unit> = listOf(
            { it.rotate(13f, 32f, 32f) }, { it.skew(.125f, 0f) },
            { it.scale(.001f, 1f) }, { it.scale(65f, 1f) }, { it.scale(-1f, 1f) })
        for (transform in transforms) {
            var boundsCalls = 0
            var draws = 0
            var layers = 0
            fun frame(painted: Boolean): IntArray {
                val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
                try {
                    val canvas = object : Canvas(bitmap) {
                        override fun saveLayer(bounds: RectF?, paint: Paint?): Int {
                            layers++; return super.saveLayer(bounds, paint)
                        }
                    }
                    transform(canvas)
                    if (painted) painter.drawOverlay(canvas, owner, {
                        boundsCalls++; RectF(0f, 0f, 48f, 48f)
                    }) { draws++; it.drawRect(0f, 0f, 48f, 48f, ink) }
                    else canvas.drawRect(0f, 0f, 48f, 48f, ink)
                    return IntArray(4096).also { bitmap.getPixels(it, 0, 64, 0, 0, 64, 64) }
                } finally { bitmap.recycle() }
            }
            assertArrayEquals(frame(false), frame(true))
            assertEquals(1, draws)
            assertEquals(0, boundsCalls)
            assertEquals(0, layers)
        }
    }

    private fun drawNativeWorksheetSelection(canvas: Canvas, range: RectF, density: Float,
                                             paperColor: Int, selectionColor: Int) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = (selectionColor and 0x00ffffff) or 0x29000000
        canvas.drawRect(range, paint)
        paint.style = Paint.Style.STROKE
        paint.color = paperColor
        paint.strokeWidth = 4f * density
        val saved = canvas.save()
        try { canvas.clipRect(range); canvas.drawRect(range, paint) }
        finally { canvas.restoreToCount(saved) }
        paint.color = selectionColor
        paint.strokeWidth = 2f * density
        canvas.drawRect(range, paint)
    }

    private fun pixels(draw: (Canvas) -> Unit): IntArray {
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        return try {
            draw(Canvas(bitmap))
            IntArray(64 * 64).also { bitmap.getPixels(it, 0, 64, 0, 0, 64, 64) }
        } finally { bitmap.recycle() }
    }

    private fun withShader(block: (Context) -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val ready = CountDownLatch(1)
        lateinit var observer: NoiseDrawable
        val callback = object : Drawable.Callback {
            override fun invalidateDrawable(who: Drawable) {
                if (NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND) != null) ready.countDown()
            }
            override fun scheduleDrawable(who: Drawable, what: Runnable, at: Long) = Unit
            override fun unscheduleDrawable(who: Drawable, what: Runnable) = Unit
        }
        instrumentation.runOnMainSync {
            observer = NoiseDrawable().apply { this.callback = callback }
            if (NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND) != null) ready.countDown()
        }
        try {
            assertTrue("Shared shader did not become ready", ready.await(5, TimeUnit.SECONDS))
            instrumentation.runOnMainSync { block(instrumentation.targetContext) }
        } finally { instrumentation.runOnMainSync { observer.callback = null } }
    }
}
