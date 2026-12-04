package app.smallthingz.alldoc.ui

import android.app.Activity
import android.app.ActivityManager
import android.content.ComponentName
import android.content.pm.ApplicationInfo
import android.os.Looper
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity

/** Called only for the exact debug Activity that ActivityScenario is currently closing. */
@android.annotation.SuppressLint("NewApi") // Both invoker call sites require API29+.
internal object FixtureTaskTeardown {
    fun finishScenarioFixture(activity: Activity) {
        var failure: Throwable? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            try { finishScenarioFixtureOnMain(activity) } catch (caught: Throwable) { failure = caught }
        }
        failure?.let { throw it }
    }

    fun finishScenarioFixtureOnMain(activity: Activity) {
        check(Looper.myLooper() == Looper.getMainLooper())
        check(android.os.Build.VERSION.SDK_INT >= 29)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val component = ComponentName(context, ReaderTestActivity::class.java)
        check(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        check(activity.javaClass == ReaderTestActivity::class.java && activity.componentName == component &&
            activity.isTaskRoot && !activity.isDestroyed)
        val taskId = activity.taskId
        check(taskId >= 0)
        // A debug root must not share its task with any other Activity (including a real reader).
        val tasks = context.getSystemService(ActivityManager::class.java).appTasks.map { task ->
            checkNotNull(task.taskInfo) { "Cannot establish fixture task ownership" }
        }
        // An earlier finishAndRemoveTask can retire the task before ActivityScenario sees DESTROYED.
        if (activity.isFinishing && tasks.none { it.taskId == taskId }) return
        val info = tasks.single { it.taskId == taskId }
        check(info.baseIntent.component == component && info.baseActivity == component &&
            info.topActivity == component && info.origActivity == null && info.numActivities == 1)
        check(info.baseIntent.data == null && info.baseIntent.clipData == null && info.baseIntent.selector == null)
        // No AndroidX EmptyActivity launch, task search/removal, or MainActivity branch.
        activity.finishAndRemoveTask()
    }
}
