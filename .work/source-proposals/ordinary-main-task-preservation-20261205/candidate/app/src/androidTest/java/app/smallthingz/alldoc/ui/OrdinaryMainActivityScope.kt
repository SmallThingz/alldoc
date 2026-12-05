package app.smallthingz.alldoc.ui

import android.app.Activity
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.UiAutomation
import android.content.ComponentName
import android.content.Intent
import android.content.res.Configuration
import android.content.pm.ActivityInfo
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.OwnedReaderActivityInvoker
import androidx.test.internal.platform.ServiceLoaderWrapper
import androidx.test.internal.platform.app.ActivityInvoker
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import app.smallthingz.alldoc.MainActivity
import java.util.Collections
import java.util.IdentityHashMap

/** A single explicitly admitted ordinary launch. Never a fallback from an owned-display case. */
@SuppressLint("NewApi") // checkAdmission rejects API<30 before this path can launch or observe.
internal object OrdinaryMainActivityScope {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val manager get() = instrumentation.targetContext.getSystemService(ActivityManager::class.java)
    private val component get() = ComponentName(instrumentation.targetContext, MainActivity::class.java)
    @Volatile private var session: Session? = null
    val active: Boolean get() = session != null

    fun checkAdmission() {
        check(Build.VERSION.SDK_INT >= 30) { "Physical fullscreen evidence requires API30+" }
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("alldocOrdinaryFullscreen") == "true") { "Ordinary fullscreen must be explicitly selected" }
        check(!args.containsKey("alldocDisplayId") && !args.containsKey("alldocNonce")) {
            "Owned-display arguments cannot enter the ordinary route"
        }
        check(!active && !ReaderActivityDisplayScope.active && !OacpActivityDisplayScope.active)
        check(!OwnedReaderObserver.isOwnedInvocation())
        check(ServiceLoaderWrapper.loadSingleServiceOrNull(ActivityInvoker::class.java) is OwnedReaderActivityInvoker) {
            "Explicit ordinary invoker branch is missing; refusing the AndroidX cleanup fallback"
        }
        check(!args.getString("alldocOrdinaryCallerPackage").isNullOrBlank()) { "An exact expected caller package is required" }
        checkFreshTarget()
    }

    private fun checkFreshTarget() {
        // AndroidX1.7.0 adds NEW_TASK|CLEAR_TASK. Never let it clear an existing target task.
        check(manager.appTasks.isEmpty()) { "Existing target app task: ordinary launch refused without cleanup" }
        instrumentation.runOnMainSync {
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            check(Stage.values().filter { it != Stage.DESTROYED }.all { monitor.getActivitiesInStage(it).isEmpty() }) {
                "A live target Activity (including an AndroidX helper) already exists"
            }
        }
    }

    fun run(intent: Intent, block: (ActivityScenario<MainActivity>) -> Unit) {
        check(Looper.myLooper() != Looper.getMainLooper())
        checkAdmission()
        val owned = Session(Intent(intent))
        synchronized(this) { check(session == null); session = owned }
        var scenario: ActivityScenario<MainActivity>? = null
        var failure: Throwable? = null
        try {
            scenario = ActivityScenario.launch(intent) // No display options or launch-for-result surrogate.
            scenario.onActivity { owned.verifyLaunched(it) }
            block(scenario)
        } catch (caught: Throwable) { failure = caught; throw caught }
        finally {
            var cleanupFailure: Throwable? = null
            fun clean(action: () -> Unit) {
                try { action() } catch (caught: Throwable) {
                    if (cleanupFailure == null) cleanupFailure = caught else cleanupFailure!!.addSuppressed(caught)
                }
            }
            // Keep the explicit invoker branch active through close and any partial-launch cleanup.
            clean { scenario?.close() }
            clean { owned.finishRemainingActivity() }
            clean { owned.awaitGoneAndCaller() }
            synchronized(this) { session = null }
            cleanupFailure?.let { failure?.addSuppressed(it) ?: throw it }
        }
    }

    fun start(intent: Intent, options: Bundle?, ordinaryStart: () -> Unit) = checkNotNull(session).start(intent, options, ordinaryStart)
    fun preCreate(activity: MainActivity) = checkNotNull(session).preCreate(activity)
    fun verify(activity: MainActivity) = checkNotNull(session).verifyLaunched(activity)
    fun finish(activity: Activity) = checkNotNull(session).finish(activity)
    fun requestNotesOrientation(activity: MainActivity, requested: Int, expected: Int, deadline: Long) =
        checkNotNull(session).requestNotesOrientation(activity, requested, expected, deadline)
    fun retireNotesOrientation() = checkNotNull(session).retireNotesOrientation()
    fun notesOrientationReady(activity: MainActivity, requested: Int, expected: Int): Boolean =
        checkNotNull(session).notesOrientationReady(activity, requested, expected)
    fun recreate(activity: Activity, ordinaryRecreate: () -> Unit) = checkNotNull(session).recreate(activity, ordinaryRecreate)

    private data class OrientationChange(
        val from: MainActivity, val requested: Int, val expected: Int, val deadline: Long,
    )

    private class Session(private val expected: Intent) {
        private val token = requireNotNull(expected.identifier)
        // Read only the caller window's identity/rectangle, never its text/tree or a global action.
        private val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        private val caller = requireNotNull(callerWindow(automation)) { "No ordinary caller window is visible" }
        private var started = false
        private var replacing = false
        private var currentActivity: MainActivity? = null
        private var notesRotation: OrientationChange? = null
        private var initialNotesOrientation: Pair<Int, Int>? = null
        private var removalRequested = false
        private val publication = TaskPublication()
        private var taskId: Int? = null
        private val activities = Collections.newSetFromMap(IdentityHashMap<Activity, Boolean>())

        init {
            check(expected.component == component && expected.action == Intent.ACTION_MAIN && expected.flags == 0 &&
                expected.data == null && expected.clipData == null && expected.selector == null)
            check(caller.owner == InstrumentationRegistry.getArguments().getString("alldocOrdinaryCallerPackage"))
            check(caller.owner !in setOf(instrumentation.targetContext.packageName, instrumentation.context.packageName,
                "com.android.systemui", "android")) { "Caller must be an ordinary external application" }
            report("callerBefore", caller.toString())
        }

        fun start(intent: Intent, options: Bundle?, ordinaryStart: () -> Unit) {
            check(!started && options == null && intent.component == component && intent.action == Intent.ACTION_MAIN &&
                intent.identifier == token && intent.flags == 0 && intent.data == null && intent.clipData == null && intent.selector == null)
            checkFreshTarget() // Immediately before the verified AndroidX invoker's CLEAR_TASK side effect.
            check(callerWindow(automation) == caller) { "Caller changed before launch" }
            started = true
            ordinaryStart()
        }

        fun preCreate(activity: MainActivity) {
            check(Looper.myLooper() == Looper.getMainLooper())
            check(started && activity.intent.component == component && activity.intent.action == Intent.ACTION_MAIN &&
                activity.intent.identifier == token && activity.isTaskRoot && activity.taskId >= 0)
            check(activity.display?.displayId == Display.DEFAULT_DISPLAY) { "Ordinary launch did not reach the physical default display" }
            if (taskId == null) {
                check(activities.isEmpty() && !replacing)
                taskId = activity.taskId
            } else {
                check(activity.taskId == taskId) { "An unrelated MainActivity cannot join the ordinary scope" }
                if (!replacing) {
                    val rotation = checkNotNull(notesRotation) { "Unrequested ordinary Activity replacement" }
                    notesRotation = null // Consume this specific request once, including a mismatched or late replacement.
                    check(SystemClock.uptimeMillis() < rotation.deadline &&
                        rotation.from === currentActivity && rotation.from.isDestroyed && rotation.from.isChangingConfigurations &&
                        activity.requestedOrientation == rotation.requested &&
                        activity.resources.configuration.orientation == rotation.expected) {
                        "Replacement does not match the requested Notes orientation"
                    }
                }
            }
            activities.add(activity) // Bound before private model construction, including injection failure.
            currentActivity = activity
            replacing = false
            notesRotation = null
            // TaskInfo can lag PRE_ON_CREATE. Direct instance/token/task admission precedes injection;
            // the published task descriptor is checked after ActivityScenario observes the Activity.
            report("task", activity.taskId.toString())
        }

        fun verify(activity: Activity) {
            check(activity is MainActivity && activity in activities && !activity.isDestroyed && activity.taskId == taskId &&
                activity.intent.identifier == token && activity.intent.component == component && activity.isTaskRoot &&
                activity.display?.displayId == Display.DEFAULT_DISPLAY) { "Ordinary Activity ownership changed" }
        }

        fun verifyLaunched(activity: Activity) {
            verify(activity)
            verifyPublishedTask()
            check(manager.appTasks.size == 1) { "Unexpected target task appeared after launch" }
        }

        fun requestNotesOrientation(activity: MainActivity, requested: Int, expected: Int, deadline: Long) {
            check(Looper.myLooper() == Looper.getMainLooper())
            check(InstrumentationRegistry.getArguments().getString("captureNotes") == "true")
            verifyLaunched(activity)
            check(currentActivity === activity && !replacing && notesRotation == null &&
                SystemClock.uptimeMillis() < deadline)
            val original = initialNotesOrientation ?: (activity.requestedOrientation to activity.resources.configuration.orientation)
                .also { initialNotesOrientation = it }
            check(expected == Configuration.ORIENTATION_PORTRAIT || expected == Configuration.ORIENTATION_LANDSCAPE)
            val request = requested to expected
            check(request == original ||
                requested == ActivityInfo.SCREEN_ORIENTATION_PORTRAIT && expected == Configuration.ORIENTATION_PORTRAIT ||
                requested == ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE && expected == Configuration.ORIENTATION_LANDSCAPE)
            notesRotation = if (activity.resources.configuration.orientation != expected)
                OrientationChange(activity, requested, expected, deadline) else null
            try { activity.requestedOrientation = requested }
            catch (failure: Throwable) { notesRotation = null; throw failure }
        }

        fun retireNotesOrientation() {
            check(InstrumentationRegistry.getArguments().getString("captureNotes") == "true")
            instrumentation.runOnMainSync { notesRotation = null }
        }

        fun notesOrientationReady(activity: MainActivity, requested: Int, expected: Int): Boolean {
            verifyLaunched(activity)
            return currentActivity === activity && notesRotation == null && activity.requestedOrientation == requested &&
                activity.resources.configuration.orientation == expected && activity.window.decorView.hasWindowFocus()
        }

        fun recreate(activity: Activity, ordinaryRecreate: () -> Unit) {
            instrumentation.runOnMainSync {
                verifyLaunched(activity)
                check(!replacing && notesRotation == null)
                replacing = true
            }
            ordinaryRecreate() // Verified1.7.0 implementation calls only activity.recreate() on main.
        }

        fun finish(activity: Activity) = runTeardownOnMain { finishOnMain(activity) }

        private fun finishOnMain(activity: Activity) {
            check(activity in activities) { "Ordinary Activity was never admitted" }
            if (removalRequested || activity.isDestroyed) return
            val root = if (activity.isFinishing) RootState.FINISHING else RootState.LIVE
            val id = checkNotNull(taskId)
            if (root == RootState.LIVE) verify(activity)
            val lookup = lookupTask(id)
            val info = lookup.match?.second
            val action = teardownAction(info, id, component, token, root,
                freshUnpublished = lookup.freshUnpublished)
            when (action) {
                TeardownAction.REMOVE_TASK -> {
                    // Keep the latch set even if the Binder outcome is uncertain.
                    removalRequested = true
                    activity.finishAndRemoveTask()
                }
                TeardownAction.FINISH_ACTIVITY -> activity.finish()
                TeardownAction.WAIT -> Unit
            }
        }

        private fun verifyPublishedTask() {
            val id = checkNotNull(taskId)
            val info = checkNotNull(lookupTask(id).match?.second) { "Newly owned task is unavailable" }
            verifyTask(info, id, component, token)
        }

        private fun lookupTask(id: Int): TaskLookup {
            val tasks = try {
                manager.appTasks.map { task -> task to task.taskInfo }
            } catch (failure: Throwable) {
                publication.observe(hasSameId = false, uncertain = true)
                throw failure
            }
            val matches = tasks.mapNotNull { (task, info) ->
                if (info?.taskId == id) task to info else null
            }
            val uncertain = tasks.any { (_, info) -> info == null } || matches.size > 1
            val freshUnpublished = publication.observe(hasSameId = matches.isNotEmpty(), uncertain = uncertain)
            if (uncertain) {
                // Uncertainty blocks removal, but must not hide a known same-ID mismatch.
                matches.forEach { (_, info) -> verifyTask(info, id, component, token) }
                return TaskLookup()
            }
            return TaskLookup(matches.singleOrNull(), freshUnpublished)
        }

        private fun runTeardownOnMain(action: () -> Unit) {
            var failure: Throwable? = null
            instrumentation.runOnMainSync {
                try { action() } catch (caught: Throwable) { failure = caught }
            }
            failure?.let { throw it }
        }

        fun finishRemainingActivity() {
            runTeardownOnMain {
                if (removalRequested) return@runTeardownOnMain
                val live = activities.filter { !it.isDestroyed && !it.isFinishing }
                check(live.size <= 1) { "Multiple live ordinary Activities during teardown" }
                live.singleOrNull()?.let(::finishOnMain)
            }
        }

        private fun removeEmptyTaskOnMain() {
            val id = taskId ?: return // Never adopt a task discovered only after a failed launch.
            if (removalRequested) return
            val (task, info) = lookupTask(id).match ?: return
            if (teardownAction(info, id, component, token, RootState.DESTROYED) == TeardownAction.REMOVE_TASK) {
                removalRequested = true
                task.finishAndRemoveTask()
            }
        }

        fun awaitGoneAndCaller() {
            await("Owned task/Activities did not disappear") {
                var destroyed = false
                runTeardownOnMain {
                    destroyed = activities.all { it.isDestroyed }
                    // A finishing Activity can still occupy its task until framework retirement.
                    if (destroyed) removeEmptyTaskOnMain()
                }
                // An unavailable descriptor is uncertainty, never proof that our task is gone.
                destroyed && manager.appTasks.all { task -> task.taskInfo?.let { it.taskId != taskId } == true }
            }
            val foreign = manager.appTasks.map { it.taskInfo?.taskId }
            if (foreign.isNotEmpty()) report("unremovedForeignTasks", foreign.toString())
            var failure: Throwable? = null
            try {
                await("Original caller root did not return; no focus recovery attempted") { callerWindow(automation) == caller }
                report("callerAfter", "root-metadata-match:$caller")
            } catch (caught: Throwable) { failure = caught }
            if (foreign.isNotEmpty()) {
                val conflict = IllegalStateException("Unexpected target tasks were preserved: $foreign")
                if (failure == null) failure = conflict else failure.addSuppressed(conflict)
            }
            failure?.let { throw it }
        }
    }

    private data class TaskLookup(
        val match: Pair<ActivityManager.AppTask, ActivityManager.RecentTaskInfo>? = null,
        val freshUnpublished: Boolean = false,
    )

    internal class TaskPublication {
        private var prepublicationClosed = false

        fun observe(hasSameId: Boolean, uncertain: Boolean): Boolean {
            if (hasSameId || uncertain) prepublicationClosed = true
            return !prepublicationClosed
        }
    }

    internal enum class RootState { LIVE, FINISHING, DESTROYED }
    internal enum class TeardownAction { FINISH_ACTIVITY, REMOVE_TASK, WAIT }

    internal fun teardownAction(
        info: ActivityManager.RecentTaskInfo?,
        taskId: Int,
        component: ComponentName,
        token: String,
        root: RootState,
        freshUnpublished: Boolean = false,
    ): TeardownAction {
        if (info != null) verifyTask(info, taskId, component, token)
        if (root == RootState.FINISHING) return TeardownAction.WAIT
        if (root == RootState.LIVE) {
            // PRE_ON_CREATE can bind the fresh root before the matching task row is published.
            if (info == null && freshUnpublished) return TeardownAction.REMOVE_TASK
            if (info != null && info.numActivities == 1 &&
                info.baseActivity == component && info.topActivity == component) return TeardownAction.REMOVE_TASK
            return TeardownAction.FINISH_ACTIVITY
        }
        if (info != null && info.numActivities == 0 && !info.isRunning &&
            info.baseActivity == null && info.topActivity == null) return TeardownAction.REMOVE_TASK
        return TeardownAction.WAIT
    }

    private fun verifyTask(info: ActivityManager.RecentTaskInfo, id: Int, component: ComponentName, token: String) {
        val base = checkNotNull(info.baseIntent) { "Owned task base intent is unavailable" }
        check(info.taskId == id && base.component == component && base.action == Intent.ACTION_MAIN &&
            base.identifier == token && info.origActivity == null &&
            (info.baseActivity == null || info.baseActivity == component) &&
            (info.topActivity == null || info.topActivity == component)) {
            "Task no longer matches the admitted root"
        }
    }

    private data class CallerWindow(val owner: String, val windowId: Int, val bounds: Rect)
    @Suppress("DEPRECATION")
    private fun callerWindow(automation: UiAutomation): CallerWindow? {
        val root = automation.rootInActiveWindow ?: return null
        return try {
            val bounds = Rect().also(root::getBoundsInScreen)
            root.packageName?.toString()?.takeIf { it.isNotBlank() && root.windowId >= 0 && !bounds.isEmpty }
                ?.let { CallerWindow(it, root.windowId, bounds) }
        } finally { root.recycle() }
    }

    private fun await(message: String, predicate: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 12000
        while (SystemClock.uptimeMillis() < end) { if (predicate()) return; SystemClock.sleep(30) }
        error(message)
    }

    private fun report(key: String, value: String) = instrumentation.sendStatus(0,
        Bundle().apply { putString("ordinaryFullscreen.$key", value) })
}
