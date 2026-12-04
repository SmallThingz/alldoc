package app.smallthingz.alldoc.ui

import android.app.ActivityManager
import androidx.test.core.app.OwnedReaderActivityInvoker
import androidx.test.internal.platform.ServiceLoaderWrapper
import androidx.test.internal.platform.app.ActivityInvoker
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage

internal fun checkOwnedPdfWindowFixtureAdmission() {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    check(ServiceLoaderWrapper.loadSingleServiceOrNull(ActivityInvoker::class.java) is OwnedReaderActivityInvoker) {
        "Exact fixture teardown invoker is missing"
    }
    if (InstrumentationRegistry.getArguments().getString("alldocDisplayId") != null) return
    // AndroidX ordinary launch adds CLEAR_TASK. Do not admit it over an existing target task.
    check(instrumentation.targetContext.getSystemService(ActivityManager::class.java).appTasks.isEmpty()) {
        "Existing target app task: fixture launch refused"
    }
    var idle = false
    instrumentation.runOnMainSync {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        idle = Stage.values().filter { it != Stage.DESTROYED }.all { monitor.getActivitiesInStage(it).isEmpty() }
    }
    check(idle) { "Existing target or test Activity: fixture launch refused" }
}
