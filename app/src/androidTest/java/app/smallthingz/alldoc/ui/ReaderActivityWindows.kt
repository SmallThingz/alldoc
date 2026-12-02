package app.smallthingz.alldoc.ui

import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.accessibilityservice.AccessibilityServiceInfo
import android.view.inspector.WindowInspector
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.MainActivity
import app.smallthingz.alldoc.ReaderTestActivity

/** Ordinary ActivityScenario lifecycle, explicitly confined to this test's display and Activity. */
internal object ReaderActivityDisplayScope {
    @Volatile private var displayId: Int? = null
    private var taskId: Int? = null
    private var cover: Activity? = null
    private const val COVER_ACTION = "app.smallthingz.alldoc.READER_LIFECYCLE_COVER"
    val active: Boolean get() = displayId != null

    fun <T> run(intent: Intent, block: (ActivityScenario<MainActivity>) -> T): T {
        val display = requireNotNull(InstrumentationRegistry.getArguments().getString("alldocDisplayId")?.toIntOrNull())
        require(display > 0) { "This reader case requires its explicit test display" }
        require(intent.component?.className == MainActivity::class.java.name)
        synchronized(this) {
            check(displayId == null) { "Reader display scopes must not overlap" }
            displayId = display
        }
        var primaryFailure: Throwable? = null
        try {
            val options = ActivityOptions.makeBasic().setLaunchDisplayId(display).toBundle()
            return ActivityScenario.launch<MainActivity>(intent, options).use { scenario ->
                scenario.onActivity { verify(it) }
                block(scenario)
            }
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            try {
                try { InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    try { cover?.finishAndRemoveTask() } finally { cover = null }
                } } catch (cleanup: Throwable) {
                    val original = primaryFailure
                    if (original == null) throw cleanup
                    if (original !== cleanup) original.addSuppressed(cleanup)
                }
            } finally { synchronized(this) { taskId = null; displayId = null } }
        }
    }

    fun start(intent: Intent, options: Bundle?) {
        val display = requireNotNull(displayId)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        require(intent.component?.className == MainActivity::class.java.name &&
            intent.component?.packageName == instrumentation.targetContext.packageName)
        require(options != null)
        check(taskId == null) { "Reader scope already owns a task" }
        // Rebuild the options from this explicit scope through public Android APIs; a Bundle
        // has no public ActivityOptions parser. Never inherit an unknown launch display.
        val launchOptions = ActivityOptions.makeBasic().setLaunchDisplayId(display).toBundle()
        val ownedIntent = Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        val launched = instrumentation.startActivitySync(ownedIntent, launchOptions)
        try { instrumentation.runOnMainSync {
            taskId = launched.taskId
            verify(launched)
        } } catch (failure: Throwable) {
            try { instrumentation.runOnMainSync {
                try { launched.finish() } finally { taskId = null }
            } } catch (cleanup: Throwable) {
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }

    fun verify(activity: Activity) {
        check(activity is MainActivity && activity.taskId == taskId &&
            activity.packageName == InstrumentationRegistry.getInstrumentation().targetContext.packageName)
        check(activity.window.decorView.display?.displayId == displayId) { "Reader Activity left its test display" }
    }

    fun stop(activity: Activity) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync { verify(activity); check(cover == null) }
        // Use a real opaque Activity on the same owned display to exercise Android onStop.
        // Its distinct component/action cannot be adopted by the MainActivity scenario.
        val intent = Intent(instrumentation.targetContext, ReaderTestActivity::class.java)
            .setAction(COVER_ACTION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        val options = ActivityOptions.makeBasic().setLaunchDisplayId(requireNotNull(displayId)).toBundle()
        val launched = instrumentation.startActivitySync(intent, options)
        cover = launched
        instrumentation.runOnMainSync {
            check(launched is ReaderTestActivity && launched.taskId != taskId &&
                launched.intent.action == COVER_ACTION && launched.window.decorView.display?.displayId == displayId)
        }
    }

    fun resume(activity: Activity) = InstrumentationRegistry.getInstrumentation().runOnMainSync {
        verify(activity)
        checkNotNull(cover) { "Reader has no owned lifecycle cover" }.finishAndRemoveTask()
        cover = null
    }

    fun finish(activity: Activity) = InstrumentationRegistry.getInstrumentation().runOnMainSync {
        var failure: Throwable? = null
        fun attempt(action: () -> Unit) {
            try { action() } catch (error: Throwable) {
                val original = failure
                if (original == null) failure = error else if (original !== error) original.addSuppressed(error)
            }
        }
        attempt { verify(activity) }
        attempt { if (activity is MainActivity && activity.taskId == taskId) activity.finish() }
        attempt { try { cover?.finishAndRemoveTask() } finally { cover = null } }
        failure?.let { throw it }
    }

    fun recreate(activity: Activity) = InstrumentationRegistry.getInstrumentation().runOnMainSync {
        verify(activity)
        check(cover == null) { "Recreation requires the reader to be resumed" }
        activity.recreate()
    }
}

/** Process-local windows belonging to this exact current Activity, including its Compose dialogs. */
internal fun Activity.readerTestWindows(): List<View> {
    ReaderActivityDisplayScope.verify(this)
    val decor = window.decorView
    val token = decor.applicationWindowToken ?: return emptyList()
    fun owns(context: Context): Boolean {
        var current = context
        repeat(16) {
            if (current === this) return true
            current = (current as? ContextWrapper)?.baseContext ?: return false
        }
        return false
    }
    return WindowInspector.getGlobalWindowViews().filter {
        it.isAttachedToWindow && it.isShown && it.display?.displayId == decor.display?.displayId &&
            (it.applicationWindowToken == token ||
                (it.findViewTreeOnBackPressedDispatcherOwner() as? ComponentDialog)?.context?.let(::owns) == true)
    }
}

/** Accessibility queries run only against the current owned reader window. */
internal class ReaderActivityWindows(
    private val scenario: ActivityScenario<MainActivity>,
    private val ordinary: Boolean = false,
) : AutoCloseable {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation = if (ordinary) instrumentation.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        else instrumentation.uiAutomation
    private val originalFlags = if (ordinary) null else automation.serviceInfo.flags
    init {
        if (originalFlags != null) {
            automation.serviceInfo = automation.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
        }
    }

    private fun windows(activity: MainActivity): List<View> {
        if (!ordinary) {
            ReaderActivityDisplayScope.verify(activity)
            return activity.readerTestWindows()
        }
        OrdinaryMainActivityScope.verify(activity)
        val decor = activity.window.decorView
        return listOfNotNull(decor.takeIf { it.isAttachedToWindow && it.isShown && it.windowToken != null &&
            it.display?.displayId == android.view.Display.DEFAULT_DISPLAY })
    }

    private data class Target(val display: Int, val window: Int, val decor: View?, val token: android.os.IBinder?)
    @Suppress("DEPRECATION")
    private fun target(): Target? {
        var result: Target? = null
        scenario.onActivity { activity ->
            val view = windows(activity).singleOrNull { it.hasWindowFocus() } ?: return@onActivity
            val node = view.createAccessibilityNodeInfo()
            try {
                if (node.windowId >= 0) result = Target(requireNotNull(view.display).displayId, node.windowId,
                    view.takeIf { ordinary }, view.windowToken.takeIf { ordinary })
            } finally { node.recycle() }
        }
        return result
    }

    @Suppress("DEPRECATION")
    fun visitRoot(test: (AccessibilityNodeInfo) -> Boolean): Boolean {
        val admitted = target() ?: return false
        if (ordinary) {
            // Bind the active root to the owned, focused decor without enumerating interactive windows.
            val root = automation.rootInActiveWindow ?: return false
            return try {
                root.windowId == admitted.window && root.packageName?.toString() == "app.smallthingz.alldoc" &&
                    target() == admitted && test(root)
            } finally { root.recycle() }
        }

        val displays = automation.windowsOnAllDisplays
        try {
            val window = displays[admitted.display]?.singleOrNull { it.id == admitted.window && it.displayId == admitted.display }
                ?: return false
            val root = window.root ?: return false
            return try {
                root.windowId == admitted.window && root.packageName?.toString() == "app.smallthingz.alldoc" &&
                    test(root)
            } finally { root.recycle() }
        } finally {
            for (index in 0 until displays.size()) displays.valueAt(index).forEach { it.recycle() }
        }
    }

    fun dispatcher(dialog: Boolean? = null): OnBackPressedDispatcher? {
        var result: OnBackPressedDispatcher? = null
        scenario.onActivity { activity ->
            val owner = windows(activity).singleOrNull { it.hasWindowFocus() }
                ?.findViewTreeOnBackPressedDispatcherOwner()
            result = owner?.takeIf {
                when (dialog) { true -> it is ComponentDialog; false -> it === activity; null -> it is ComponentDialog || it === activity }
            }?.onBackPressedDispatcher
        }
        return result
    }

    fun back() {
        val owner = checkNotNull(dispatcher()) { "The reader has no focused owned Back dispatcher: ${diagnostic()}" }
        scenario.onActivity { activity ->
            val current = windows(activity).singleOrNull { it.hasWindowFocus() }
                ?.findViewTreeOnBackPressedDispatcherOwner()?.onBackPressedDispatcher
            check(current === owner) { "The reader Back owner changed before dispatch" }
            owner.onBackPressed()
        }
    }

    @Suppress("DEPRECATION")
    fun diagnostic(): String {
        var result = "No current reader Activity"
        scenario.onActivity { activity ->
            val requested = InstrumentationRegistry.getArguments().getString("alldocDisplayId")
            result = "requestedDisplay=$requested, actualDisplay=${activity.window.decorView.display?.displayId}; ownedWindows=" +
                windows(activity).joinToString { view ->
                    val node = view.createAccessibilityNodeInfo()
                    try { "${node.windowId}(focused=${view.hasWindowFocus()}, size=${view.width}x${view.height})" }
                    finally { node.recycle() }
                }
        }
        return result
    }

    override fun close() {
        originalFlags?.let { savedFlags ->
            automation.serviceInfo = automation.serviceInfo.apply { flags = savedFlags }
        }
    }
}

/** One ActivityScenario's fixture task; no process-wide lifetime survives fixture closure. */
internal class ReaderFixtureActivityScope {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private var taskId: Int? = null
    private var displayId: Int? = null
    private var cover: Activity? = null
    val active: Boolean get() = taskId != null

    companion object {
        fun requestedDisplay(): Int? {
            val args = InstrumentationRegistry.getArguments()
            // Older bound-run invocations keep their existing listener path; ordinary display
            // selection has no listener, nonce, timer or host-admission dependency.
            if (args.containsKey("alldocNonce")) return null
            return args.getString("alldocDisplayId")?.let {
                requireNotNull(it.toIntOrNull()?.takeIf { value -> value > 0 }) { "Invalid test display" }
            }
        }
        private const val COVER_ACTION = "app.smallthingz.alldoc.TEST_LIFECYCLE_COVER"
    }

    fun accepts(intent: Intent): Boolean = requestedDisplay() != null &&
        intent.component?.className == ReaderTestActivity::class.java.name &&
        intent.component?.packageName == instrumentation.targetContext.packageName

    fun start(intent: Intent, options: Bundle?) {
        check(!active)
        val display = requireNotNull(requestedDisplay())
        require(accepts(intent) && options != null)
        val launchOptions = ActivityOptions.makeBasic().setLaunchDisplayId(display).toBundle()
        val launched = instrumentation.startActivitySync(Intent(intent).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK), launchOptions)
        instrumentation.runOnMainSync {
            taskId = launched.taskId
            displayId = display
            verify(launched)
        }
    }

    fun owns(activity: Activity): Boolean = active && activity is ReaderTestActivity && activity.taskId == taskId
    private fun verify(activity: Activity) {
        check(owns(activity) && activity.window.decorView.display?.displayId == displayId) {
            "Fixture Activity does not belong to this scenario's task/display"
        }
    }

    fun stop(activity: Activity) {
        instrumentation.runOnMainSync { verify(activity); check(cover == null) }
        // ActivityScenario compares Intent action before component when observing recreation.
        // This distinct-action instance is a neutral, opaque target-process Activity, so Android
        // performs the real stop; the scenario cannot mistake it for its document fixture.
        val intent = Intent(instrumentation.targetContext, ReaderTestActivity::class.java)
            .setAction(COVER_ACTION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        val options = ActivityOptions.makeBasic().setLaunchDisplayId(requireNotNull(displayId)).toBundle()
        val launched = instrumentation.startActivitySync(intent, options)
        cover = launched
        instrumentation.runOnMainSync {
            check(launched is ReaderTestActivity && launched.taskId != taskId &&
                launched.intent.action == COVER_ACTION && launched.window.decorView.display?.displayId == displayId)
        }
    }

    fun resume(activity: Activity) = instrumentation.runOnMainSync {
        verify(activity)
        val parked = checkNotNull(cover) { "Fixture has no owned lifecycle cover" }
        parked.finishAndRemoveTask()
        cover = null
    }

    fun finish(activity: Activity) = instrumentation.runOnMainSync {
        check(owns(activity))
        verify(activity)
        try {
            if (android.os.Build.VERSION.SDK_INT >= 29) FixtureTaskTeardown.finishScenarioFixtureOnMain(activity)
            else activity.finish() // Preserve the existing API28 path; TaskInfo fields need API29.
        }
        finally {
            cover?.finishAndRemoveTask()
            cover = null
            taskId = null
            displayId = null
        }
    }

    fun recreate(activity: Activity) = instrumentation.runOnMainSync {
        verify(activity)
        check(cover == null) { "Recreation requires the fixture to be resumed" }
        activity.recreate()
    }
}
