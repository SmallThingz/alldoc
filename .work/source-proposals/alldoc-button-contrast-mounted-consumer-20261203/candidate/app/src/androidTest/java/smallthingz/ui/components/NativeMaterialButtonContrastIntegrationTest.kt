package smallthingz.ui.components

import android.app.ActivityManager
import android.content.ComponentName
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Looper
import android.view.Display
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.OwnedReaderActivityInvoker
import androidx.test.internal.platform.ServiceLoaderWrapper
import androidx.test.internal.platform.app.ActivityInvoker
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.ui.OwnedReaderObserver
import app.smallthingz.alldoc.ui.launchReaderTestActivity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.widget.FrameLayout
import androidx.core.graphics.ColorUtils
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.animation.ColorTransition
import smallthingz.ui.animation.view.ViewColorTransition
import smallthingz.ui.text.font.createFontFamilyResolver
import smallthingz.ui.unit.Density

/** Mounted real button and raster paint; deterministic clock samples, not PixelCopy or timing claims. */
@RunWith(AndroidJUnit4::class)
class NativeMaterialButtonContrastIntegrationTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val disabledFill = 0xff222222.toInt()
    private val disabledInk = 0x61c4c7c7
    private val saveFill = 0xff9ccfd7.toInt()
    private val saveInk = 0xff0d474e.toInt()
    private val stopFill = 0xff0f0f0f.toInt()
    private val stopInk = saveFill

    @Test fun enabledAlphaTransitionPaintsReadableLabelAndIconFromFirstFrameThroughRetarget() = withButton { f ->
        val label = f.button.label
        val input = f.button.nativeClickEndpoint
        val background = f.button.background
        for ((fill, ink) in listOf(saveFill to saveInk, stopFill to stopInk)) {
            f.seed(false, disabledFill, disabledInk)
            f.bind(true, fill, ink)
            assertTrue(f.button.isEnabled)
            assertFalse("First enabled paint precedes interpolation", f.motion.isInterpolating)
            assertEquals(disabledInk, f.state.color(1))
            assertTrue("Positive control: uncorrected enabled alpha is unreadable",
                ColorUtils.calculateContrast(f.state.color(1), f.state.color(0)) < 4.5)
            f.assertReadable()
            for (ms in listOf(8, 24, 48, 80, 120, 160)) {
                f.frame(ms)
                f.assertReadable()
            }
            assertEquals("Keep target fill", fill, f.button.sampledContainerColor)
            assertEquals("Keep target ink", ink, f.publishedInk())
            assertFalse(f.motion.isInterpolating)
        }

        f.seed(false, disabledFill, disabledInk)
        f.bind(true, saveFill, saveInk)
        f.frame(32)
        val retainedRaw = f.state.color(1)
        assertTrue(Color.alpha(retainedRaw) < 255)
        f.bind(true, stopFill, stopInk)
        assertFalse("Retarget also has an elapsed-zero paint", f.motion.isInterpolating)
        assertEquals("Retarget retains raw motion, not corrected output", retainedRaw, f.state.color(1))
        f.assertReadable()
        for (ms in listOf(8, 40, 80, 160)) {
            f.frame(ms)
            f.assertReadable()
        }
        assertEquals(stopInk, f.publishedInk())
        assertSame(label, f.button.label)
        assertSame(input, f.button.nativeClickEndpoint)
        assertSame(background, f.button.background)
        assertEquals(Rect(0, 0, 200, 56), Rect(f.button.left, f.button.top, f.button.right, f.button.bottom))
        assertEquals("Color publication never activates the action", 0, f.clicks)
    }

    @Test fun opaqueDisabledStatusKeepsReadableFirstPaintAfterInterruptedEnabledTransition() = withButton { f ->
        val label = f.button.label
        val input = f.button.nativeClickEndpoint
        val statusInk = 0xffc4c7c7.toInt()
        for (targetInk in listOf(statusInk, disabledInk)) {
            f.seed(false, disabledFill, disabledInk)
            f.bind(true, stopFill, stopInk, "Working")
            f.frame(32)
            val retainedFill = f.state.color(0)
            val retainedInk = f.state.color(1)
            assertTrue(Color.alpha(retainedInk) in 1..254)
            assertTrue("Positive control: the interrupted raw alpha is unreadable",
                ColorUtils.calculateContrast(retainedInk, retainedFill) < 4.5)
            f.assertReadable()

            f.bindAtCurrentFrame(false, stopFill, targetInk, "Stopping")
            assertFalse(f.button.isEnabled)
            assertFalse(f.button.isFocusable)
            assertFalse("Inspect the actual elapsed-zero publication", f.motion.isInterpolating)
            assertEquals(retainedFill, f.state.color(0))
            assertEquals("Retarget raw motion, not the corrected enabled paint", retainedInk, f.state.color(1))
            if (targetInk == statusInk) {
                f.assertReadable()
                for (ms in listOf(8, 40, 80, 120, 160)) {
                    f.frame(ms)
                    f.assertReadable()
                }
            } else {
                // A deliberately translucent disabled target must not inherit the opaque clamp.
                assertEquals(retainedInk, f.publishedInk())
                for (ms in listOf(8, 40, 80, 120, 160)) {
                    f.frame(ms)
                    assertEquals(f.state.color(0), f.button.sampledContainerColor)
                    assertEquals(f.state.color(1), f.publishedInk())
                }
            }
            assertEquals(stopFill, f.button.sampledContainerColor)
            assertEquals("Settled target remains exact", targetInk, f.publishedInk())
            assertFalse(f.motion.isInterpolating)
        }
        assertSame(label, f.button.label)
        assertSame(input, f.button.nativeClickEndpoint)
        assertEquals("Status paint never activates the action", 0, f.clicks)
    }

    @Test fun disabledAndIntentionalTranslucencyKeepTheirPaintAndOpaqueEndpointsStayExact() = withButton { f ->
        fun unchanged(enabled: Boolean, initialFill: Int, initialInk: Int, targetFill: Int, targetInk: Int) {
            f.seed(enabled, initialFill, initialInk)
            f.bind(enabled, targetFill, targetInk)
            for (ms in listOf(0, 8, 40, 80, 160)) {
                f.frame(ms)
                assertEquals("Unchanged raw fill at $ms", f.state.color(0), f.button.sampledContainerColor)
                assertEquals("Do not correct intentional/disabled paint at $ms", f.state.color(1), f.publishedInk())
            }
            assertEquals(targetFill, f.button.sampledContainerColor)
            assertEquals(targetInk, f.publishedInk())
        }
        unchanged(false, disabledFill, disabledInk, stopFill, 0x61556677)
        unchanged(true, disabledFill, disabledInk, saveFill, 0x809ccfd7.toInt())
        unchanged(true, 0x80222222.toInt(), disabledInk, 0x809ccfd7.toInt(), saveInk)

        // Preserve the existing opaque-to-opaque intermediate contrast protection.
        f.seed(true, Color.BLACK, Color.WHITE)
        f.bind(true, Color.WHITE, Color.BLACK)
        var correctedIntermediate = false
        for (ms in listOf(0, 8, 24, 40, 64, 80, 120, 160)) {
            f.frame(ms)
            if (f.motion.isInterpolating && ColorUtils.calculateContrast(f.state.color(1), f.state.color(0)) < 4.5)
                correctedIntermediate = true
            f.assertReadable()
        }
        assertTrue("Exercise legacy low-contrast opaque interpolation", correctedIntermediate)
        assertEquals(Color.WHITE, f.button.sampledContainerColor)
        assertEquals(Color.BLACK, f.publishedInk())

        // This is transition protection, not a rewrite of intentionally chosen endpoint colors.
        val lowContrastEndpoint = 0xff888888.toInt()
        f.bind(true, Color.WHITE, lowContrastEndpoint)
        f.frame(160)
        assertEquals(lowContrastEndpoint, f.publishedInk())
        assertEquals(0, f.clicks)
    }

    private class Fixture(val button: NativeMaterialButtonView, val icon: ColorDrawable) {
        var clicks = 0
        private val motionField = NativeMaterialButtonView::class.java.getDeclaredField("colorMotion").apply { isAccessible = true }
        private val publish = NativeMaterialButtonView::class.java.getDeclaredMethod("publishColors").apply { isAccessible = true }
        private val inkField = NativeMaterialButtonView::class.java.getDeclaredField("displayedInk").apply { isAccessible = true }
        val motion: ViewColorTransition
        val state: ColorTransition
        private var origin = 0L

        init {
            (motionField.get(button) as? ViewColorTransition)?.close()
            // Only the test clock/scale is controlled; the real button bind and paint remain intact.
            motion = ViewColorTransition(button, intArrayOf(Color.BLACK, Color.WHITE),
                { publish.invoke(button) }, { 1f })
            motionField.set(button, motion)
            state = ViewColorTransition::class.java.getDeclaredField("state").run {
                isAccessible = true
                get(motion) as ColorTransition
            }
        }

        fun seed(enabled: Boolean, fill: Int, ink: Int) {
            button.bind("Save", enabled, fill, ink, onClick = { clicks++ })
            motion.snap(fill, ink)
        }

        fun bind(enabled: Boolean, fill: Int, ink: Int, text: String = "Save") {
            button.bind(text, enabled, fill, ink, onClick = { clicks++ })
            origin = ColorTransition::class.java.getDeclaredField("lastFrame").run {
                isAccessible = true
                checkNotNull(get(state) as Long?)
            }
        }

        fun bindAtCurrentFrame(enabled: Boolean, fill: Int, ink: Int, text: String) {
            // retarget samples max(now, lastFrame). Freeze that sample beyond wall-clock
            // execution so slow raster assertions cannot advance this interrupted transition.
            // Subsequent frames remain explicit; the whole fixture runs in one Main turn.
            ColorTransition::class.java.getDeclaredField("lastFrame").apply {
                isAccessible = true
                set(state, Long.MAX_VALUE / 2)
            }
            bind(enabled, fill, ink, text)
        }

        fun frame(ms: Int) {
            // Stay in this one Main turn: no queued frame can race these deterministic samples.
            state.frame(origin + ms * 1_000_000L, 1f)
            publish.invoke(button)
        }

        fun publishedInk(): Int = inkField.getInt(button)

        fun assertReadable() {
            val fill = button.sampledContainerColor
            val ink = publishedInk()
            assertEquals("Contrast must not change the raw fill", state.color(0), fill)
            assertEquals(255, Color.alpha(fill))
            assertTrue("Current published composite ink must contrast with current fill",
                ColorUtils.calculateContrast(ink, fill) >= 4.5)
            layout(button)
            val bitmap = Bitmap.createBitmap(button.width, button.height, Bitmap.Config.ARGB_8888)
            try {
                button.draw(Canvas(bitmap))
                val content = button.getChildAt(0)
                val x = content.left + icon.bounds.centerX()
                val y = content.top + icon.bounds.centerY()
                val iconPixel = bitmap.getPixel(x, y)
                if (Color.alpha(ink) == 255)
                    assertEquals("Opaque corrected icon paint", ink, iconPixel)
                assertEquals("Real button backing", fill, bitmap.getPixel(button.width / 2, 4))
                val label = button.label
                val textPixels = IntArray(label.width * label.height)
                bitmap.getPixels(textPixels, 0, label.width, content.left + label.left,
                    content.top + label.top, label.width, label.height)
                assertTrue("Actual text and icon use the same composited ink", textPixels.any { it == iconPixel })
                assertTrue("Actual composited icon contrast", ColorUtils.calculateContrast(iconPixel, fill) >= 4.5)
            } finally { bitmap.recycle() }
        }
    }

    private fun withButton(block: (Fixture) -> Unit): Unit {
        val args = InstrumentationRegistry.getArguments()
        check(listOf("alldocNonce", "alldocDisplayId", "markupDisplayId").none(args::containsKey)) {
            "This AllDoc consumer admits only the ordinary default-display invocation"
        }
        check(!OwnedReaderObserver.isOwnedInvocation()) { "An observer-owned invocation is not this ordinary fixture" }
        check(ServiceLoaderWrapper.loadSingleServiceOrNull(ActivityInvoker::class.java) is OwnedReaderActivityInvoker) {
            "The existing AllDoc owned ActivityInvoker service is required"
        }
        val target = instrumentation.targetContext
        val component = ComponentName(target, ReaderTestActivity::class.java)
        val manager = checkNotNull(target.getSystemService(ActivityManager::class.java))
        fun taskId(info: ActivityManager.RecentTaskInfo): Int =
            if (Build.VERSION.SDK_INT >= 29) info.taskId else info.id
        val before = manager.appTasks.map { checkNotNull(it.taskInfo) }
        check(before.none { it.baseIntent.component == component || it.baseActivity == component || it.topActivity == component }) {
            "A pre-existing ReaderTestActivity task must not be adopted or removed"
        }
        val beforeIds = before.map(::taskId).toSet()
        var ownedTaskId: Int? = null
        var owner: ReaderTestActivity? = null
        fun verifyOwner(activity: ReaderTestActivity) {
            check(Looper.myLooper() == Looper.getMainLooper())
            check(target.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
            check(activity.javaClass == ReaderTestActivity::class.java && activity.componentName == component &&
                activity.isTaskRoot && !activity.isDestroyed && activity.taskId >= 0)
            check(activity.window.decorView.display?.displayId == Display.DEFAULT_DISPLAY)
            check(activity.taskId !in beforeIds && (ownedTaskId == null || activity.taskId == ownedTaskId))
            val info = manager.appTasks.map { checkNotNull(it.taskInfo) }.single { taskId(it) == activity.taskId }
            check(info.baseIntent.component == component && info.baseActivity == component &&
                info.topActivity == component && info.origActivity == null && info.numActivities == 1)
            check(info.baseIntent.data == null && info.baseIntent.clipData == null && info.baseIntent.selector == null)
        }
        val scenario: ActivityScenario<ReaderTestActivity> = launchReaderTestActivity()
        var button: NativeMaterialButtonView? = null
        var root: FrameLayout? = null
        var primaryFailure: Throwable? = null
        try {
            scenario.onActivity { activity ->
                owner = activity
                verifyOwner(activity)
                ownedTaskId = activity.taskId
                val view = NativeMaterialButtonView(activity, false, NativeUiAppearance.Default.buttons.filled.labelStyle,
                    Density(1f, 2f), createFontFamilyResolver(activity),
                    NativeMaterialButtonStyle(horizontalPaddingDp = 12, verticalPaddingDp = 0,
                        minimumWidthDp = 48, minimumHeightDp = 48, iconSizeDp = 24)) {}
                button = view
                view.bind("Save", false, disabledFill, disabledInk)
                root = FrameLayout(activity).also {
                    it.isFocusableInTouchMode = true
                    it.descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
                    it.addView(view, FrameLayout.LayoutParams(200, 56))
                    activity.setContentView(it)
                    it.requestFocus()
                }
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                check(activity === owner)
                verifyOwner(activity)
                val view = checkNotNull(button)
                assertTrue("Use a genuinely mounted view", view.isAttachedToWindow && view.isShown)
                assertEquals("Fixture must remain on the ordinary default display", Display.DEFAULT_DISPLAY,
                    checkNotNull(view.display).displayId)
                assertFalse("The fixture root owns focus; no platform focus layer in this color-only oracle", view.hasFocus())
                val icon = ColorDrawable(Color.WHITE)
                view.setLeadingIcon(icon)
                layout(view)
                block(Fixture(view, icon))
            }
        } catch (failure: Throwable) {
            primaryFailure = failure
        } finally {
            fun cleanup(action: () -> Unit) {
                try { action() } catch (failure: Throwable) {
                    val primary = primaryFailure
                    if (primary == null) primaryFailure = failure else if (primary !== failure) primary.addSuppressed(failure)
                }
            }
            cleanup { main { button?.close() } }
            cleanup { main { root?.removeAllViews() } }
            // Direct exact-instance removal also covers API28, whose ordinary invoker fallback
            // does not provide the API29 FixtureTaskTeardown removal guarantee.
            cleanup { main {
                val activity = owner
                if (activity != null && ownedTaskId != null && !activity.isDestroyed) {
                    verifyOwner(activity)
                    activity.finishAndRemoveTask()
                }
            } }
            cleanup { scenario.close() }
            cleanup {
                ownedTaskId?.let { id ->
                    check(manager.appTasks.none { taskId(checkNotNull(it.taskInfo)) == id }) {
                        "The exact fixture-owned task was not retired"
                    }
                }
            }
        }
        primaryFailure?.let { throw it }
    }

    private fun main(action: () -> Unit) {
        var failure: Throwable? = null
        instrumentation.runOnMainSync { try { action() } catch (problem: Throwable) { failure = problem } }
        failure?.let { throw it }
    }

    companion object {
        private fun layout(view: View) {
            view.measure(View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(56, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        }
    }
}
