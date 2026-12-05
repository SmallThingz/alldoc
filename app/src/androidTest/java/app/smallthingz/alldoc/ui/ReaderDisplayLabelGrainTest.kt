package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.text.Layout
import android.text.Spanned
import android.text.TextUtils
import android.text.method.SingleLineTransformationMethod
import android.text.method.TransformationMethod
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.editing.MarkdownEditSource
import app.smallthingz.alldoc.editing.MarkdownSourceCodec
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppTheme
import kotlin.math.abs
import kotlin.math.ceil
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeText
import smallthingz.ui.controls.ControlPalette

@RunWith(AndroidJUnit4::class)
class ReaderDisplayLabelGrainTest {
    @Test fun boundDisplayLabelsGrainOnlyEligibleGlyphs(): Unit = ReaderPersistenceTest().Fixture().use { fixture ->
        val appearance = AppAppearance(AppTheme.DARK, paper = false, tint = false)
        fixture.launch(width = 0)
        fixture.act { it.updateAppAppearance(appearance) }
        fixture.await { it.appAppearance == appearance }

        val name = "README\r\n" + "wide draft title ".repeat(6) + "טיוטה.md"
        val bytes = "# Draft\n".toByteArray()
        val owner = ViewModelStore()
        launchReaderTestActivity().use { scenario ->
            awaitReaderArtworkTexture()
            var admittedModel: MarkdownEditModel? = null
            try {
                scenario.onActivity { activity ->
                    val colors = NativeReaderTheme.palette(activity, appearance)
                    assertTrue(colors.dark)
                    val palette = NativeControlStyle(colors).palette
                    val settings = NativeReaderSettings(activity, fixture.reader, null, {}, {}, {}, {}, {})
                    try {
                        settings.bind(true)
                        activity.setContentView(settings.view)
                        layout(settings.view, 560)
                        val title = nativeTestViews(settings.view).filterIsInstance<NativeText>()
                            .single { it.isAccessibilityHeading && it.text.toString() == "Settings" }
                        val flat = assertGrained("Settings heading", title, palette)
                        // Identity output keeps the same glyphs while exercising the custom transform guard.
                        title.transformationMethod = object : TransformationMethod {
                            override fun getTransformation(source: CharSequence, view: View): CharSequence = source
                            override fun onFocusChanged(view: View, sourceText: CharSequence, focused: Boolean,
                                direction: Int, previouslyFocusedRect: Rect?) = Unit
                        }
                        layout(settings.view, 560)
                        assertArrayEquals("Custom transform keeps Settings glyphs flat with grain enabled", flat, pixels(title))
                    } finally {
                        settings.dispose()
                    }

                    val bar = NativeReaderFindBar(activity)
                    try {
                        bar.applyPalette(colors)
                        val count = "8 / 88"
                        val query = "draft"
                        bar.bind(query, count, enabled = true, unavailable = false, textFallbackAvailable = false,
                            retryAvailable = false, active = true, inputAllowed = { true }, onQuery = {},
                            onStep = {}, onClose = {}, onFallbackOrRetry = {})
                        activity.setContentView(bar)
                        val statuses = nativeTestViews(bar).filterIsInstance<NativeText>()
                            .filter { it.text.toString() == count }.toList()
                        assertEquals(2, statuses.size)
                        val inline = statuses.single { it.parent is FrameLayout }
                        val stacked = statuses.single { it !== inline }
                        layout(bar, ceil(480 * bar.resources.configuration.fontScale.coerceAtLeast(1f)).toInt())
                        assertStatus(inline, stacked, palette, "Inline Find count")
                        layout(bar, 280)
                        assertStatus(stacked, inline, palette, "Stacked Find count")
                    } finally {
                        bar.release()
                    }

                    admittedModel = MarkdownEditModel(fixture.application).also { owner.put("display-label-drafts", it) }
                }
                val model = requireNotNull(admittedModel)
                runBlocking {
                    withTimeout(20_000) { model.state.first { it.hydrated && it.writesReady && !it.recoveryChecking } }
                }
                scenario.onActivity { model.begin { MarkdownEditSource(bytes, name, MarkdownSourceCodec.hash(bytes)) } }
                runBlocking {
                    withTimeout(20_000) { model.state.first { it.displayedName == name && !it.loading && it.writesReady } }
                }
                scenario.onActivity { activity ->
                    val route = NativeReaderEditRoute(activity, model, {}, {}, { AppTheme.DARK }, appAppearance = { appearance })
                    try {
                        route.bind(true)
                        activity.setContentView(route.view)
                        val title = nativeTestViews(route.view).filterIsInstance<NativeText>()
                            .single { it.isAccessibilityHeading && it.contentDescription?.toString() == name }
                        layout(route.view, 320)
                        assertEquals(TextUtils.TruncateAt.MIDDLE, title.ellipsize)
                        assertEquals(1, title.layout.lineCount)
                        val start = title.layout.getEllipsisStart(0)
                        val removed = title.layout.getEllipsisCount(0)
                        assertTrue("Draft retains both ends in one line", start > 0 && removed > 0 && start + removed < name.length)
                        assertGrained("Draft heading", title, NativeControlStyle(NativeReaderTheme.palette(activity, appearance)).palette)

                        val mapped = name.replace('\r', '\uFEFF').replace('\n', ' ')
                        val titleWidth = ceil(Layout.getDesiredWidth(mapped, title.paint)).toInt() +
                            title.compoundPaddingLeft + title.compoundPaddingRight
                        val headerAllowance = route.view.width - title.width
                        layoutPixels(route.view, headerAllowance + titleWidth + 2, route.view.height)
                        assertEquals(1, title.layout.lineCount)
                        assertEquals(0, title.layout.getEllipsisCount(0))
                        assertEquals(mapped, title.layout.text.toString())
                        assertDraftAccessibility(title, name)
                    } finally {
                        route.dispose()
                    }
                }
            } finally {
                val tasks = mutableListOf<Job>()
                scenario.onActivity {
                    val model = admittedModel
                    if (model != null) {
                        tasks += requireNotNull(model.viewModelScope.coroutineContext[Job])
                        checkpointOwner(model)?.let(tasks::add)
                        owner.clear()
                        checkpointOwner(model)?.let(tasks::add)
                    }
                }
                runBlocking { withTimeout(20_000) { tasks.distinct().forEach { it.join() } } }
            }
        }
    }

    private fun checkpointOwner(model: MarkdownEditModel): Job? = MarkdownEditModel::class.java
        .getDeclaredField("checkpointOwner").apply { isAccessible = true }.get(model) as Job?

    private fun assertDraftAccessibility(title: NativeText, name: String) {
        assertEquals(name, title.text.toString())
        assertEquals(name, title.contentDescription?.toString())
        val stock = TextView(title.context).apply {
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.MIDDLE
            text = name
            contentDescription = name
            isAccessibilityHeading = true
            importantForAccessibility = title.importantForAccessibility
            layoutDirection = title.layoutDirection
            textDirection = title.textDirection
            textAlignment = title.textAlignment
            gravity = title.gravity
            includeFontPadding = title.includeFontPadding
            setPadding(title.paddingLeft, title.paddingTop, title.paddingRight, title.paddingBottom)
            setLineSpacing(title.lineSpacingExtra, title.lineSpacingMultiplier)
            paint.set(title.paint)
        }
        val parent = title.parent as ViewGroup
        parent.addView(stock)
        try {
            stock.measure(exact(title.width), exact(title.height))
            stock.layout(title.left, title.top, title.right, title.bottom)
            assertTrue(title.isAttachedToWindow && stock.isAttachedToWindow)
            assertSame(title.transformationMethod, stock.transformationMethod)
            assertEquals(title.layout.text.toString(), stock.layout.text.toString())
            val node = title.createAccessibilityNodeInfo()
            val reference = stock.createAccessibilityNodeInfo()
            try {
                assertTrue(node.isHeading)
                assertEquals(name, node.contentDescription?.toString())
                assertEquals(reference.text?.toString(), node.text?.toString())
            } finally {
                @Suppress("DEPRECATION")
                node.recycle()
                @Suppress("DEPRECATION")
                reference.recycle()
            }
        } finally {
            parent.removeView(stock)
        }
    }

    private fun assertStatus(visible: NativeText, hidden: NativeText, palette: ControlPalette, label: String) {
        assertTrue("$label shown after layout", visible.isShown && visible.width > 0 && visible.height > 0)
        assertEquals(View.GONE, hidden.visibility)
        assertFalse(visible.isClickable)
        assertEquals(TextUtils.TruncateAt.END, visible.ellipsize)
        assertGrained(label, visible, palette.copy(accent = palette.content))
    }

    private fun assertGrained(label: String, view: NativeText, palette: ControlPalette): IntArray {
        val stock = SingleLineTransformationMethod.getInstance()
        val transform = view.transformationMethod
        assertTrue("$label is shown", view.isShown)
        val diagnostic = "$label stored=${textType(view.text)} layout=${textType(view.layout?.text)} " +
            "transform=${transform?.javaClass?.name} stock=${transform === stock}"
        assertSame(diagnostic, stock, transform)
        val ink = view.currentTextColor
        assertEquals("$label settled semantic ink", palette.content, ink)
        assertEquals(255, Color.alpha(ink))
        val grain = pixels(view)
        val flat = try {
            view.applyPalette(palette.copy(surfacePreset = null))
            assertEquals("$label retains its ink", ink, view.currentTextColor)
            pixels(view)
        } finally {
            view.applyPalette(palette)
        }
        assertTrue("$label provides transparent backing", flat.any { it == Color.TRANSPARENT })
        assertEquals("$diagnostic capture size", flat.size, grain.size)
        var changedCore = 0
        val changedColors = mutableSetOf<Int>()
        for (i in flat.indices) {
            val alpha = Color.alpha(flat[i])
            val actualAlpha = Color.alpha(grain[i])
            val tolerance = if (alpha in 1..254) 1 else 0
            if (abs(alpha - actualAlpha) > tolerance) fail("$diagnostic alpha $alpha -> $actualAlpha at pixel $i")
            if (flat[i] == ink && grain[i] != ink) {
                changedCore++
                changedColors += grain[i]
            }
        }
        assertTrue("$diagnostic changed only $changedCore fully opaque original-ink pixels", changedCore > 8)
        assertTrue("$diagnostic changed core pixels must have nonuniform RGB", changedColors.size > 1)
        assertArrayEquals("$diagnostic restores its grained draw", grain, pixels(view))
        return flat
    }

    private fun pixels(view: NativeText): IntArray {
        assertNull(view.background)
        assertNull(view.foreground)
        require(view.width > 0 && view.height > 0)
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        try {
            view.draw(Canvas(bitmap))
            return IntArray(bitmap.width * bitmap.height).also {
                bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            }
        } finally { bitmap.recycle() }
    }

    private fun textType(text: CharSequence?): String {
        val type = text?.javaClass?.name ?: return "null"
        if (text !is Spanned) return type
        return type + text.getSpans(0, text.length, Any::class.java).joinToString(prefix = "[", postfix = "]") {
            it.javaClass.simpleName
        }
    }

    private fun layout(view: View, widthDp: Int) {
        val density = view.resources.displayMetrics.density
        layoutPixels(view, (widthDp * density).toInt(), (680 * density).toInt())
    }

    private fun layoutPixels(view: View, width: Int, height: Int) {
        view.measure(exact(width), exact(height))
        view.layout(0, 0, width, height)
    }

    private fun exact(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
}
