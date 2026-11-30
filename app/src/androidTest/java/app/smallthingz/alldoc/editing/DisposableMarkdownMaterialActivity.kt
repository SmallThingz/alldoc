package app.smallthingz.alldoc.editing

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Shared only by the four Markdown status and replacement-notice paint fixtures. */
internal fun withDisposableMarkdownMaterialActivity(block: (ActivityScenario<MarkdownEditResultActivity>) -> Unit) {
    check(Looper.myLooper() != Looper.getMainLooper())
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val context = instrumentation.targetContext
    check(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
        "Markdown material disposal requires a debug target"
    }
    val manager = checkNotNull(context.getSystemService(ActivityManager::class.java))
    // AndroidX adds NEW_TASK | CLEAR_TASK. Refuse before that launch if any target task exists.
    check(manager.appTasks.isEmpty()) { "Markdown material launch requires a fresh target task" }
    val component = ComponentName(context, MarkdownEditResultActivity::class.java)
    val action = "${context.packageName}.test.MARKDOWN_MATERIAL.${UUID.randomUUID()}"
    val monitor = ActivityLifecycleMonitorRegistry.getInstance()
    val observed = MarkdownMaterialObservation(component, action)
    var scenario: ActivityScenario<MarkdownEditResultActivity>? = null
    var fixture: MarkdownMaterialOwner? = null
    var observing = false
    var primaryFailure: Throwable? = null
    try {
        instrumentation.runOnMainSync { monitor.addLifecycleCallback(observed.callback) }
        observing = true
        val launched = ActivityScenario.launch<MarkdownEditResultActivity>(Intent(action).setComponent(component))
        scenario = launched
        launched.onActivity { activity ->
            check(activity === observed.requireActivity()) { "Markdown scenario did not bind the observed fixture" }
            fixture = inspectMarkdownMaterialOwner(activity, manager, component, action)
        }
        block(launched)
    } catch (failure: Throwable) {
        primaryFailure = failure
        throw failure
    } finally {
        if (observing) {
            var cleanupFailure: Throwable? = null
            try {
                destroyMarkdownMaterialOwner(observed, fixture, manager, component, action)
                scenario?.let {
                    check(it.state == Lifecycle.State.DESTROYED) { "Markdown scenario close requires DESTROYED" }
                    it.close()
                }
            } catch (failure: Throwable) {
                cleanupFailure = failure
            }
            try {
                instrumentation.runOnMainSync { monitor.removeLifecycleCallback(observed.callback) }
            } catch (failure: Throwable) {
                val earlier = cleanupFailure
                if (earlier == null) cleanupFailure = failure else earlier.addSuppressed(failure)
            }
            cleanupFailure?.let { primaryFailure?.addSuppressed(it) ?: throw it }
        }
    }
}

private class MarkdownMaterialObservation(component: ComponentName, action: String) {
    val created = CountDownLatch(1)
    val destroyed = CountDownLatch(1)
    private val main = Handler(Looper.getMainLooper())
    private var activity: MarkdownEditResultActivity? = null
    private var ambiguous = false
    val callback = ActivityLifecycleCallback { candidate, stage ->
        if (candidate is MarkdownEditResultActivity && candidate.componentName == component && candidate.intent.action == action) {
            val current = activity
            if (current == null) activity = candidate else if (current !== candidate) ambiguous = true
            if (stage == Stage.CREATED) created.countDown()
            if (stage == Stage.DESTROYED && candidate === activity) {
                // Let ActivityScenario's observer consume this same main-thread lifecycle event.
                main.post { destroyed.countDown() }
            }
        }
    }

    fun requireActivity(): MarkdownEditResultActivity {
        check(!ambiguous) { "More than one Markdown material Activity matched this launch" }
        return checkNotNull(activity)
    }
}

private data class MarkdownMaterialOwner(
    val activity: MarkdownEditResultActivity,
    val taskId: Int,
    val originalIntent: Intent,
    val owner: MarkdownEditResultOwner,
    val attachment: Any,
)

private val markdownOwnerField = MarkdownEditResultActivity::class.java.getDeclaredField("owner").apply { isAccessible = true }
private val markdownAttachmentField = MarkdownEditResultActivity::class.java.getDeclaredField("attachment").apply { isAccessible = true }

private fun inspectMarkdownMaterialOwner(
    activity: MarkdownEditResultActivity,
    manager: ActivityManager,
    component: ComponentName,
    action: String,
): MarkdownMaterialOwner {
    check(activity.javaClass == MarkdownEditResultActivity::class.java && activity.componentName == component &&
        activity.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 &&
        activity.isTaskRoot && activity.taskId >= 0 && !activity.isDestroyed && !activity.isFinishing) {
        "Markdown material Activity no longer owns its debug task root"
    }
    check(activity.callingActivity == null && activity.callingPackage == null) {
        "Markdown material Activity unexpectedly has a result caller"
    }
    fun emptyFixtureIntent(intent: Intent): Boolean {
        val launchFlags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        return intent.action == action && intent.component == component &&
            (intent.`package` == null || intent.`package` == component.packageName) &&
            intent.data == null && intent.type == null && intent.clipData == null && intent.selector == null &&
            (Build.VERSION.SDK_INT < 29 || intent.identifier == null) &&
            intent.categories.isNullOrEmpty() && intent.extras?.isEmpty != false &&
            intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0 && intent.flags and launchFlags.inv() == 0
    }
    val original = activity.intent
    check(emptyFixtureIntent(original)) { "Markdown material Activity has an unexpected launch or document request" }
    val task = checkNotNull(manager.appTasks.singleOrNull()?.taskInfo) { "Expected one owned Markdown task" }
    check(matchesMarkdownMaterialTask(task, activity.taskId, component, ::emptyFixtureIntent)) {
        "Markdown material task identity or activity count changed"
    }
    // Read the Activity's actual owner and token without creating a replacement ViewModel.
    val owner = markdownOwnerField.get(activity) as MarkdownEditResultOwner
    val attachment = checkNotNull(markdownAttachmentField.get(activity))
    check(owner.state.value === MarkdownEditResultOwner.Phase.Admission && !owner.isAdmitted(attachment)) {
        "Markdown material Activity has an admitted editing session"
    }
    return MarkdownMaterialOwner(activity, activity.taskId, original, owner, attachment)
}

@Suppress("DEPRECATION")
private fun matchesMarkdownMaterialTask(
    task: ActivityManager.RecentTaskInfo,
    taskId: Int,
    component: ComponentName,
    emptyFixtureIntent: (Intent) -> Boolean,
): Boolean {
    if (Build.VERSION.SDK_INT >= 29) {
        return task.taskId == taskId && task.origActivity == null && task.numActivities == 1 &&
            task.baseActivity == component && task.topActivity == component && emptyFixtureIntent(task.baseIntent)
    }
    // On API 28 these public fields live directly on RecentTaskInfo. The newer TaskInfo
    // superclass is absent, so use those same public fields without linking against it.
    val legacy = ActivityManager.RecentTaskInfo::class.java
    return task.id == taskId && legacy.getField("origActivity").get(task) == null &&
        legacy.getField("numActivities").getInt(task) == 1 &&
        legacy.getField("baseActivity").get(task) == component && legacy.getField("topActivity").get(task) == component &&
        emptyFixtureIntent(legacy.getField("baseIntent").get(task) as Intent)
}

private fun destroyMarkdownMaterialOwner(
    observed: MarkdownMaterialObservation,
    admitted: MarkdownMaterialOwner?,
    manager: ActivityManager,
    component: ComponentName,
    action: String,
) {
    val deadline = SystemClock.uptimeMillis() + 5_000
    fun remaining() = (deadline - SystemClock.uptimeMillis()).coerceAtLeast(0)
    check(observed.created.await(remaining(), TimeUnit.MILLISECONDS)) {
        "Exact Markdown material launch did not deliver CREATED"
    }
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    var removalFailure: Throwable? = null
    instrumentation.runOnMainSync {
        try {
            val current = inspectMarkdownMaterialOwner(observed.requireActivity(), manager, component, action)
            if (admitted != null) {
                check(current.activity === admitted.activity && current.taskId == admitted.taskId &&
                    current.originalIntent === admitted.originalIntent && current.owner === admitted.owner &&
                    current.attachment === admitted.attachment) { "Markdown material task, launch, or owner changed" }
            }
            current.activity.finishAndRemoveTask()
        } catch (failure: Throwable) {
            removalFailure = failure
        }
    }
    removalFailure?.let { throw it }
    check(observed.destroyed.await(remaining(), TimeUnit.MILLISECONDS)) {
        "Owned Markdown Activity did not deliver DESTROYED"
    }
    while (manager.appTasks.isNotEmpty()) {
        check(remaining() > 0) { "Owned Markdown task did not retire after destruction" }
        SystemClock.sleep(16)
    }
}
