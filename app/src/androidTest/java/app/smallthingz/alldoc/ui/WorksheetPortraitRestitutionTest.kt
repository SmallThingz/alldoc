package app.smallthingz.alldoc.ui

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.SystemClock
import android.view.Display
import android.view.Surface
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith

/** Restores the specific Clock portrait geometry lost in Worksheet terminal 81633. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 30)
class WorksheetPortraitRestitutionTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val manager get() = instrumentation.targetContext.getSystemService(ActivityManager::class.java)
    private val displayManager get() = instrumentation.targetContext.getSystemService(DisplayManager::class.java)

    @Test fun restoreClockPortraitGeometryAfterWorksheet81633() {
        val args = InstrumentationRegistry.getArguments()
        val nonce = requireNotNull(args.getString("alldocRestore81633Nonce"))
        require(nonce.matches(Regex("[0-9a-f]{32}")))
        require(listOf("alldocDisplayId", "alldocNonce", "listener", "alldocHeadless", "captureNotes",
            "alldocOrdinaryFullscreen").none(args::containsKey))
        check(!OrdinaryMainActivityScope.active && !ReaderActivityDisplayScope.active &&
            !OacpActivityDisplayScope.active && !OwnedReaderObserver.isOwnedInvocation())
        val automation = instrumentation.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)

        data class CallerRoot(val owner: String?, val windowId: Int, val bounds: Rect)
        @Suppress("DEPRECATION")
        fun caller(): CallerRoot? {
            val root = automation.rootInActiveWindow ?: return null
            return try {
                val bounds = Rect().also(root::getBoundsInScreen)
                CallerRoot(root.packageName?.toString(), root.windowId, bounds)
            } finally { root.recycle() }
        }
        @Suppress("DEPRECATION")
        fun contextRotation() = displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.rotation

        val before = caller()
        val beforeContextRotation = contextRotation()
        val displayBounds = Rect(0, 0, 2400, 1080)
        // The host independently verifies the live active/focused accessibility window and physical rotation.
        val hostWindowId = requireNotNull(args.getString("alldocRestore81633WindowId")).toInt()
        val hostWindowBounds = requireNotNull(Rect.unflattenFromString(
            requireNotNull(args.getString("alldocRestore81633WindowBounds"))))
        // Exact fresh 81913 observation for this failure; the host must revalidate before launch.
        check(hostWindowId == LANDSCAPE_WINDOW_ID && hostWindowBounds == Rect(93, 0, 2400, 1080))
        check(before != null && before.owner == CLOCK && before.windowId == hostWindowId &&
            !before.bounds.isEmpty && displayBounds.contains(before.bounds) &&
            Rect.intersects(hostWindowBounds, before.bounds)) {
            "Expected retained landscape Clock root, observed caller=$before target-context rotation=$beforeContextRotation"
        }
        val context = instrumentation.targetContext
        val component = ComponentName(context, ReaderTestActivity::class.java)
        val token = "worksheet-portrait-81633-$nonce"
        val intent = Intent(context, ReaderTestActivity::class.java).setAction(Intent.ACTION_MAIN)
            .setIdentifier(token).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)

        checkOwnedPdfWindowFixtureAdmission()
        val admitted = caller()
        check(admitted == before) {
            "Landscape Clock root changed before launch, before=$before admission=$admitted " +
                "target-context rotation=${contextRotation()}"
        }
        checkOwnedPdfWindowFixtureAdmission()

        var task = -1
        fun verify(activity: ReaderTestActivity) {
            val decor = activity.window.decorView
            check(activity.componentName == component && activity.intent.identifier == token &&
                activity.isTaskRoot && activity.taskId == task && task >= 0 &&
                decor.display?.displayId == Display.DEFAULT_DISPLAY)
            val info = checkNotNull(manager.appTasks.single().taskInfo)
            check(info.taskId == task && info.baseIntent.identifier == token && info.baseIntent.component == component &&
                info.baseActivity == component && info.topActivity == component && info.numActivities == 1)
        }

        var ownedStartRotation = -1
        var ownedPortraitRotation = -1
        ActivityScenario.launch<ReaderTestActivity>(intent).use { scenario ->
            scenario.onActivity { activity ->
                task = activity.taskId
                verify(activity)
                ownedStartRotation = checkNotNull(activity.window.decorView.display).rotation
                check(ownedStartRotation == Surface.ROTATION_90 &&
                    activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
            await("Owned fixture did not settle at portrait rotation 0") {
                var ready = false
                scenario.onActivity { activity ->
                    verify(activity)
                    val decor = activity.window.decorView
                    ownedPortraitRotation = checkNotNull(decor.display).rotation
                    ready = activity.requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_PORTRAIT &&
                        activity.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT &&
                        ownedPortraitRotation == Surface.ROTATION_0 && decor.hasWindowFocus() &&
                        decor.isAttachedToWindow && !decor.isLayoutRequested && decor.width == 1080 && decor.height == 2400
                }
                ready
            }
            // The existing ordinary fixture invoker removes this exact ReaderTestActivity task on close.
            // Keep its portrait request until destruction, since releasing it early can keep a prior angle.
        }

        var returned: CallerRoot? = null
        await("Portrait Clock geometry did not return after the owned task closed") {
            val observed = caller()
            returned = observed?.takeIf {
                it.owner == CLOCK && it.windowId >= 0 && it.bounds == Rect(0, 0, 1080, 2400) &&
                    manager.appTasks.isEmpty()
            }
            returned != null
        }
        val after = checkNotNull(returned)
        val receipt = JSONObject().put("nonce", nonce).put("originalTerminal", "81633/1 FAIL")
            .put("ownedTask", task).put("callerPackage", CLOCK).put("beforeWindowId", before.windowId)
            .put("hostWindowId", hostWindowId).put("hostWindowBounds", hostWindowBounds.flattenToString())
            .put("originalResultSha256", "079c0765d27554736f9b9174cb1811c16573ca2d6424475563ffecfcd0d666bc")
            .put("afterWindowId", after.windowId).put("beforeBounds", before.bounds.flattenToString())
            .put("afterBounds", after.bounds.flattenToString())
            .put("beforeContextRotation", beforeContextRotation ?: JSONObject.NULL)
            .put("afterContextRotation", contextRotation() ?: JSONObject.NULL)
            .put("ownedStartRotation", ownedStartRotation).put("ownedPortraitRotation", ownedPortraitRotation)
        instrumentation.addResults(Bundle().apply { putString("alldoc.worksheetPortraitRestitution", receipt.toString()) })
    }

    private fun await(message: String, ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5_000
        var stable = 0
        while (SystemClock.uptimeMillis() < deadline) {
            stable = if (ready()) stable + 1 else 0
            if (stable == 2 && SystemClock.uptimeMillis() < deadline) return
            SystemClock.sleep(30)
        }
        error(message)
    }

    private companion object {
        const val CLOCK = "com.android.deskclock"
        const val LANDSCAPE_WINDOW_ID = 26388
    }
}
