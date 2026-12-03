package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Build
import android.view.PixelCopy
import android.view.View
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import android.os.SystemClock
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.PopupWindow
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.LibraryCategory
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.roundToInt
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.components.NativeChip
import smallthingz.ui.components.NativeGroupLayout
import smallthingz.ui.reverb.ReverbDesign
import smallthingz.ui.R as UiR

@RunWith(AndroidJUnit4::class)
class NativeLibraryFilterThemeTest {
    @get:Rule val deadline = ReaderNativePortDeadline()

    @android.annotation.TargetApi(34)
    @Test fun retainedFilterUsesAnchoredThemeFillAndKeepsGrainWithPaperOff() {
        launchReaderTestActivity().use { scenario ->
            lateinit var controls: NativeLibraryControls
            lateinit var editor: EditText
            var mounted: NativeLibraryControls? = null
            lateinit var popup: PopupWindow
            lateinit var panel: NativeGroupLayout
            lateinit var focusRow: NativeChip
            val focusHistory = JSONArray()
            val hidden = setOf(LibraryCategory.BOOKS)
            var callbacks = 0
            var darkPixels: IntArray? = null
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val args = InstrumentationRegistry.getArguments()
            val nonce = args.getString("alldocEvidenceNonce")
            val captures = JSONArray()
            val output = nonce?.let {
                require(it.matches(Regex("[0-9a-fA-F]{8,64}")))
                check(Build.VERSION.SDK_INT >= 34) { "Popup window PixelCopy requires SDK34+" }
                check(!args.containsKey("alldocDisplayId") && !args.containsKey("alldocNonce"))
                File(instrumentation.targetContext.cacheDir, "library-filter-$it").also { directory ->
                    check(directory.mkdir()) { "Evidence nonce must be fresh" }
                }
            }
            val receipt = JSONObject().put("nonce", nonce).put("selector",
                "app.smallthingz.alldoc.ui.NativeLibraryFilterThemeTest#retainedFilterUsesAnchoredThemeFillAndKeepsGrainWithPaperOff")
                .put("fixture", "owned synthetic query/category state; no document")
                .put("colorOracleFocus", "explicit category focus; padding outside row indication")
                .put("defaultFocusAppearance", "UNQUALIFIED; initial focus metadata only")
                .put("captures", captures).put("focusHistory", focusHistory).put("captureStatus", "incomplete")
            var capturesComplete = false
            fun main(action: () -> Unit) {
                deadline.check()
                scenario.onActivity { activity -> activity.verifyTestDisplay(); action() }
            }
            fun await(label: String, ready: () -> Boolean) {
                val end = deadline.conditionDeadline()
                while (true) {
                    var done = false
                    main { done = ready() }
                    if (done) return
                    assertTrue(label, SystemClock.elapsedRealtime() < end)
                    deadline.check(end)
                    SystemClock.sleep(20)
                }
            }
            fun capture(view: View, phase: Int, appearance: AppAppearance, role: String) {
                val directory = requireNotNull(output)
                val committed = CountDownLatch(1)
                val frameCommit = Runnable { committed.countDown() }
                lateinit var crop: Rect
                lateinit var token: android.os.IBinder
                lateinit var root: View
                fun checkSource() {
                    assertSame(popup, controls.currentFilterMenu)
                    assertTrue(popup.isShowing && popup.contentView.hasWindowFocus())
                    assertSame("A category, not the scrolling container, owns focus", focusRow, popup.contentView.findFocus())
                    assertTrue(view.isAttachedToWindow && view.isShown && view.isHardwareAccelerated)
                    assertEquals(0, view.display.displayId)
                    assertEquals("draft", editor.text.toString())
                    assertEquals(1, editor.selectionStart); assertEquals(4, editor.selectionEnd)
                    assertEquals(0, callbacks)
                }
                main {
                    checkSource()
                    token = requireNotNull(view.windowToken); root = view.rootView
                    val location = IntArray(2).also(view::getLocationInWindow)
                    crop = Rect(location[0], location[1], location[0] + view.width, location[1] + view.height)
                    check(crop.width() > 0 && crop.height() > 0)
                    view.viewTreeObserver.registerFrameCommitCallback(frameCommit)
                    view.invalidate()
                }
                fun remaining() = (deadline.conditionDeadline(2_000) - SystemClock.elapsedRealtime()).coerceAtLeast(1)
                try { assertTrue("Owned $role frame commit timed out", committed.await(remaining(), TimeUnit.MILLISECONDS)) }
                finally { scenario.onActivity { view.viewTreeObserver.unregisterFrameCommitCallback(frameCommit) } }
                val copied = CompletableFuture<Bitmap>()
                try {
                    main {
                        checkSource()
                        assertSame(token, view.windowToken); assertSame(root, view.rootView)
                        val request = PixelCopy.Request.Builder.ofWindow(view).setSourceRect(Rect(crop)).build()
                        PixelCopy.request(request, Executor { it.run() }) { result ->
                            if (result.status == PixelCopy.SUCCESS) {
                                if (!copied.complete(result.bitmap)) result.bitmap.recycle()
                            } else copied.completeExceptionally(AssertionError("$role PixelCopy status ${result.status}"))
                        }
                    }
                    val bitmap = copied.get(remaining(), TimeUnit.MILLISECONDS)
                    try {
                        main {
                            checkSource()
                            assertSame(token, view.windowToken); assertSame(root, view.rootView)
                            val location = IntArray(2).also(view::getLocationInWindow)
                            assertEquals(crop, Rect(location[0], location[1], location[0] + view.width, location[1] + view.height))
                        }
                        assertEquals(crop.width(), bitmap.width); assertEquals(crop.height(), bitmap.height)
                        val png = File(directory, "phase-$phase-$role.png")
                        check(png.createNewFile())
                        png.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                        val hash = MessageDigest.getInstance("SHA-256").digest(png.readBytes())
                            .joinToString("") { "%02x".format(it.toInt() and 255) }
                        captures.put(JSONObject().put("phase", phase).put("theme", appearance.theme.name)
                            .put("paper", appearance.paper).put("tint", appearance.tint).put("role", role)
                            .put("method", "PixelCopy.ofWindow(View), after frame commit; not display composition")
                            .put("cropInWindow", JSONArray(listOf(crop.left, crop.top, crop.right, crop.bottom)))
                            .put("query", "draft").put("selection", JSONArray(listOf(1, 4)))
                            .put("hidden", JSONArray(hidden.map { it.name })).put("png", png.name).put("sha256", hash))
                        if (role == "popup") {
                            var expected = 0
                            main { expected = ReverbDesign.appearance.modals.anchoredPanel.surfaceColor(
                                NativeReaderTheme.palette(controls.context, appearance).colorScheme) }
                            val sampleRect = Rect(bitmap.width / 2 - 32, controls.context.readerDp(4),
                                bitmap.width / 2 + 32, controls.context.readerDp(4) + 2)
                            main {
                                val rowBounds = Rect(0, 0, focusRow.width, focusRow.height)
                                panel.offsetDescendantRectToMyCoords(focusRow, rowBounds)
                                assertTrue("The color sample stays above the focused row and its indication",
                                    sampleRect.bottom <= rowBounds.top)
                                assertFalse("The panel itself must not carry a focus highlight", panel.isFocused)
                            }
                            val sample = IntArray(128)
                            bitmap.getPixels(sample, 0, 64, sampleRect.left, sampleRect.top, 64, 2)
                            captures.getJSONObject(captures.length() - 1)
                                .put("expectedArgb", "%08x".format(expected))
                                .put("sampleBoundsInCrop", JSONArray(listOf(sampleRect.left, sampleRect.top, sampleRect.right, sampleRect.bottom)))
                                .put("sampleArgb", JSONArray(sample.map { "%08x".format(it) }))
                                .put("focusClass", focusRow.javaClass.name)
                            assertTrue("Copied popup must contain visible foreground texture", sample.distinct().size > 1)
                            assertTrue("Copied popup must match this phase, not a stale LIGHT/DARK frame", sample.all { pixel ->
                                pixel ushr 24 == 255 && listOf(0, 8, 16).all { shift ->
                                    kotlin.math.abs(((pixel ushr shift) and 255) - ((expected ushr shift) and 255)) <= 24
                                }
                            })
                        }
                    } finally { bitmap.recycle() }
                } catch (failure: Throwable) {
                    // A late completion owns its bitmap; never recycle a destination still in flight.
                    copied.whenComplete { bitmap, _ -> bitmap?.takeUnless { it.isRecycled }?.recycle() }
                    copied.cancel(false)
                    throw failure
                }
            }
            try {
                scenario.onActivity { activity ->
                    activity.verifyTestDisplay()
                    controls = NativeLibraryControls(activity)
                    mounted = controls
                    controls.apply {
                        onQueryChange = { callbacks++ }
                        onHiddenTypesChange = { callbacks++ }
                        onSortChange = { callbacks++ }
                        render("draft", hidden, true, true)
                        editor = nativeTestViews(this).filterIsInstance<EditText>().single()
                        editor.setSelection(1, 4)
                    }
                    val root = FrameLayout(activity).apply {
                        val margin = activity.readerDp(16)
                        setPadding(margin, margin, margin, margin)
                        ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
                            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                            view.setPadding(safe.left + margin, safe.top + margin, safe.right + margin, safe.bottom + margin)
                            insets
                        }
                        addView(controls, FrameLayout.LayoutParams(activity.readerDp(280), ViewGroup.LayoutParams.WRAP_CONTENT))
                    }
                    activity.setContentView(root)
                    ViewCompat.requestApplyInsets(root)
                }
                await("Controls attach on the ordinary fixture window") { controls.width > 0 && controls.hasWindowFocus() }
                val appearances = listOf(
                    AppAppearance(AppTheme.LIGHT, paper = false, tint = false),
                    AppAppearance(AppTheme.DARK, paper = false, tint = false),
                    AppAppearance(AppTheme.DARK, paper = true, tint = false),
                )
                for ((index, appearance) in appearances.withIndex()) {
                    var expectedRange = 0L
                    main {
                        val theme = NativeReaderTheme.palette(controls.context, appearance)
                        val style = NativeControlStyle(theme)
                        val fill = ReverbDesign.appearance.modals.anchoredPanel.surfaceColor(theme.colorScheme)
                        val foreground = theme.colorScheme.surfaceContainerHigh
                        // Resolved Light has its own popup resource override; the generic lift is not its policy.
                        // These tint=false DARK phases keep the AMOLED 4% white-overlay oracle.
                        val expectedFill = if (theme.dark) popupFromForeground(foreground, 255) else
                            controls.resources.getColor(UiR.color.native_default_light_popup, controls.context.theme)
                        assertEquals("Anchored menu uses the resolved Light popup role or AMOLED lift", expectedFill, fill)
                        assertNotEquals("Foreground and popup are distinct materials", foreground, fill)
                        if (theme.dark) assertEquals("Published AMOLED anchored-menu fill", 0xff171717.toInt(), fill)
                        expectedRange = AllDocAppearance.foregroundBackground(style.palette, fill).paintedTextSurface
                        controls.applyStyle(style, theme.colorScheme)
                        if (index == 0) {
                            val filter = nativeTestViews(controls).single {
                                it.isClickable && it.contentDescription == "Filter documents"
                            }
                            assertTrue(filter.performClick())
                            popup = requireNotNull(controls.currentFilterMenu)
                            panel = (popup.contentView as ViewGroup).getChildAt(0) as NativeGroupLayout
                        }
                        assertSame("Theme changes retain the open filter", popup, controls.currentFilterMenu)
                    }
                    if (index == 0) {
                        await("Default popup attaches and lays out before focus is observed") {
                            popup.isShowing && popup.contentView.hasWindowFocus() && panel.isLaidOut && panel.width > 0
                        }
                        main {
                            val previousFocus = popup.contentView.findFocus()
                            val before = JSONObject().put("phase", index)
                                .put("beforeClass", previousFocus?.javaClass?.name ?: JSONObject.NULL)
                                .put("beforeDefaultHighlight", previousFocus?.defaultFocusHighlightEnabled ?: JSONObject.NULL)
                                .put("beforePressed", previousFocus?.isPressed ?: JSONObject.NULL)
                                .put("beforeHovered", previousFocus?.isHovered ?: JSONObject.NULL)
                                .put("beforeInTouchMode", popup.contentView.isInTouchMode)
                                .put("frameworkUiMode", controls.resources.configuration.uiMode)
                            previousFocus?.let { focused ->
                                val location = IntArray(2).also(focused::getLocationInWindow)
                                before.put("beforeBoundsInWindow", JSONArray(listOf(location[0], location[1],
                                    location[0] + focused.width, location[1] + focused.height)))
                            }
                            focusHistory.put(before)
                            focusRow = nativeTestViews(panel).filterIsInstance<NativeChip>().first()
                            // This qualifies category-focused surface paint only. Default-focus appearance
                            // remains unqualified; retain its observed metadata before changing local focus.
                            focusRow.isFocusableInTouchMode = true
                            assertTrue(focusRow.requestFocus())
                            before.put("afterClass", popup.contentView.findFocus()?.javaClass?.name ?: JSONObject.NULL)
                        }
                    }
                    main { assertSame("The actual category row retains focus", focusRow, popup.contentView.findFocus()) }
                    await("Filter reaches the exact shared anchored fill/grain range: $appearance") {
                        popup.isShowing && panel.width >= 64 && panel.height > controls.context.readerDp(8) &&
                            panel.paintedTextSurface == expectedRange
                    }
                    var pixels = IntArray(0)
                    await("Opaque textured filter padding is painted: $appearance") {
                        // Top-center 8dp padding is clear of rows, rounded corners and border.
                        val bitmap = Bitmap.createBitmap(64, 2, Bitmap.Config.ARGB_8888)
                        try {
                            val canvas = Canvas(bitmap)
                            canvas.translate(-(panel.width / 2 - 32).toFloat(), -controls.context.readerDp(4).toFloat())
                            panel.draw(canvas)
                            pixels = IntArray(128)
                            bitmap.getPixels(pixels, 0, 64, 0, 0, 64, 2)
                            pixels.all { it ushr 24 == 255 } && pixels.distinct().size > 1
                        } finally { bitmap.recycle() }
                    }
                    main {
                        assertEquals("draft", editor.text.toString())
                        assertEquals(1, editor.selectionStart)
                        assertEquals(4, editor.selectionEnd)
                        val rows = nativeTestViews(popup.contentView).filterIsInstance<NativeChip>().toList()
                        assertEquals(LibraryCategory.available.size, rows.size)
                        for (category in LibraryCategory.available) {
                            assertEquals(category !in hidden,
                                rows.single { it.contentDescription == "Library: ${category.label}" }.isChecked)
                        }
                        assertEquals("Repainting must not change query, filter or sort", 0, callbacks)
                    }
                    if (output != null) {
                        lateinit var activityContent: View
                        scenario.onActivity { activityContent = it.findViewById(android.R.id.content) }
                        capture(activityContent, index, appearance, "activity")
                        capture(panel, index, appearance, "popup")
                    }
                    if (index == 1) darkPixels = pixels
                    if (index == 2) assertArrayEquals("App paper does not switch off foreground grain", darkPixels, pixels)
                }
                capturesComplete = true
            } finally {
                try {
                    output?.let { directory ->
                        receipt.put("captureStatus", if (capturesComplete) "captured" else "incomplete_or_failed")
                        File(directory, "receipt.json").writeText(receipt.toString(2))
                    }
                } finally { scenario.onActivity { mounted?.release() } }
            }
        }
    }
    /** Independent sRGB source-over oracle; shared Color.copy quantizes4% alpha to10/255. */
    private fun popupFromForeground(foreground: Int, neutral: Int): Int {
        require(foreground ushr 24 == 255 && neutral in listOf(0, 255))
        val alpha = (.04f * 255f).roundToInt()
        fun channel(shift: Int): Int {
            val base = (foreground ushr shift) and 255
            return (base * (255 - alpha) + neutral * alpha + 127) / 255
        }
        return (0xff shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }
}
