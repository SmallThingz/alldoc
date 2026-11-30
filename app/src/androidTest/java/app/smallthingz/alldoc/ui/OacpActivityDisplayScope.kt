package app.smallthingz.alldoc.ui

import android.app.Activity
import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.oacp.DocumentCapabilityActivity

/** Only the named OACP test may launch this Activity, on its explicitly admitted display. */
internal object OacpActivityDisplayScope {
    private const val SELECTOR = "app.smallthingz.alldoc.oacp.DocumentCapabilityActivityTest#pickerChoiceAndCancelSurviveRecreation"
    @Volatile private var displayId: Int? = null
    private var taskId: Int? = null
    val active: Boolean get() = displayId != null

    fun <T> run(intent: Intent, block: (ActivityScenario<DocumentCapabilityActivity>) -> T): T {
        val args = InstrumentationRegistry.getArguments()
        require(args.getString("class") == SELECTOR) { "OACP scope requires its exact test selector" }
        require(!args.containsKey("alldocNonce")) { "OACP scope cannot replace an owned observer invocation" }
        val display = requireNotNull(args.getString("alldocDisplayId")?.toIntOrNull()?.takeIf { it > 0 }) {
            "OACP scope requires its explicit test display"
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        require(intent.component?.className == DocumentCapabilityActivity::class.java.name &&
            intent.component?.packageName == context.packageName)
        require(context.packageManager.hasSystemFeature(PackageManager.FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS))
        require(context.getSystemService(DisplayManager::class.java).getDisplay(display) != null)
        if (Build.VERSION.SDK_INT >= 29) require(context.getSystemService(ActivityManager::class.java)
            .isActivityStartAllowedOnDisplay(context, display, intent))
        synchronized(this) {
            check(displayId == null) { "OACP display scopes must not overlap" }
            displayId = display
        }
        try {
            val options = ActivityOptions.makeBasic().setLaunchDisplayId(display).toBundle()
            return ActivityScenario.launch<DocumentCapabilityActivity>(intent, options).use { scenario ->
                scenario.onActivity { verify(it) }
                block(scenario)
            }
        } finally {
            synchronized(this) { taskId = null; displayId = null }
        }
    }

    fun start(intent: Intent, options: Bundle?) {
        val display = requireNotNull(displayId)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        require(intent.component?.className == DocumentCapabilityActivity::class.java.name &&
            intent.component?.packageName == instrumentation.targetContext.packageName && options != null)
        check(taskId == null) { "OACP scope already owns a task" }
        val launched = instrumentation.startActivitySync(Intent(intent).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK),
            ActivityOptions.makeBasic().setLaunchDisplayId(display).toBundle())
        try {
            instrumentation.runOnMainSync { taskId = launched.taskId; verify(launched) }
        } catch (failure: Throwable) {
            try { instrumentation.runOnMainSync { launched.finish(); taskId = null } }
            catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    fun verify(activity: Activity) {
        check(activity.javaClass == DocumentCapabilityActivity::class.java && activity.taskId == taskId &&
            activity.packageName == InstrumentationRegistry.getInstrumentation().targetContext.packageName)
        check(activity.window.decorView.display?.displayId == displayId) { "OACP Activity left its test display" }
    }

    fun finish(activity: Activity) = InstrumentationRegistry.getInstrumentation().runOnMainSync {
        verify(activity)
        activity.finish()
    }

    fun recreate(activity: Activity) = InstrumentationRegistry.getInstrumentation().runOnMainSync {
        verify(activity)
        activity.recreate()
    }
}
