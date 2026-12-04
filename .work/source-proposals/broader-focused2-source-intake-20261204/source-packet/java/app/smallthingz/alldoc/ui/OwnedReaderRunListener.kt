package app.smallthingz.alldoc.ui

import android.app.Activity
import android.app.ActivityOptions
import android.content.Intent
import android.content.Context
import android.content.ContextWrapper
import android.app.KeyguardManager
import android.os.Bundle
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.View
import android.view.inspector.WindowInspector
import androidx.activity.ComponentDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.core.app.OwnedReaderActivityInvoker
import androidx.test.internal.platform.ServiceLoaderWrapper
import androidx.test.internal.platform.app.ActivityInvoker
import app.smallthingz.alldoc.MainActivity
import app.smallthingz.alldoc.ReaderTestActivity
import org.json.JSONObject
import org.junit.runner.Description
import org.junit.runner.Result
import org.junit.runner.notification.RunListener
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Loaded only by the exact -e listener argument of the separately admitted owned QA attempt. */
class OwnedReaderRunListener : RunListener() {
    // AndroidJUnitRunner constructs listeners on main; run-start precedes test work on its worker.
    override fun testRunStarted(description: Description) {
        OwnedReaderObserver.install()
    }
    override fun testStarted(description: Description) {
        OwnedReaderObserver.testStarted(description.className + "#" + description.methodName)
    }
    override fun testRunFinished(result: Result) {
        OwnedReaderObserver.emit("run-finished", mapOf("tests" to result.runCount))
        OwnedReaderObserver.flushReceipts()
        // Do not disarm the watchdog: runner completion is not proof of process termination.
    }
}


internal object OwnedReaderObserver {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val args get() = InstrumentationRegistry.getArguments()
    private val queue = ArrayBlockingQueue<String>(128)
    private val sequence = AtomicInteger()
    @Volatile private var installed = false
    @Volatile private var fault: String? = null
    @Volatile private var deliveredSequence = 0
    @Volatile private var hostAdmitted = false
    private lateinit var nonce: String
    private lateinit var selector: String
    private lateinit var stopFile: File
    private lateinit var goFile: File
    private var deadline = 0L
    private var displayId = 0
    private var expectedUid = 0
    private var birth = 0L
    private var active: Activity? = null
    private var knownActivity: Activity? = null
    private var readyActivity: Activity? = null
    private var readyToken: String? = null
    private var started = false
    private var closingActivity: Activity? = null
    private var destroyedLatch: CountDownLatch? = null
    private const val COAST_SELECTOR = "app.smallthingz.alldoc.ui.ReaderWorksheetTest#panCoastsAndCancellationOrSheetReplacementCannotMoveTheNewOwner"
    private const val TEXT_ZOOM_SELECTOR = "app.smallthingz.alldoc.ui.ReaderTextTransitionTest#retainedNativeTextZoomActionsRejectInactiveAndSearchOwnership"
    private val mainActivitySelectors = setOf(
        "app.smallthingz.alldoc.ui.ReaderChromeTest#explicitTextViewPersistsSearchReplacesTheTopBarAndReaderActionsStayAtTheBottom",
        "app.smallthingz.alldoc.ui.ReaderChromeTest#savedVisualPreviewsTogglePageViewsWithoutAnExtraPanel",
        "app.smallthingz.alldoc.ui.ReaderChromeTest#searchTransitionsFromStableRasterWithoutSemanticPolling",
    )

    fun expectedActivityClass(): Class<out Activity> {
        check(installed) { "Owned observer is not installed" }
        return if (selector in mainActivitySelectors) MainActivity::class.java else ReaderTestActivity::class.java
    }

    private enum class OwnerLifecycle { IDLE, STOPPING, STOPPED, RESUMING, COMPLETE }
    private var ownerLifecycle = OwnerLifecycle.IDLE

    /** These two exact owned tests drive Compose's LifecycleOwner, not an OS background transition. */
    fun moveRetainedOwnerLifecycle(activity: ReaderTestActivity, state: Lifecycle.State) {
        check(Looper.myLooper() == Looper.getMainLooper())
        check(isOwnedInvocation() && started && hostAdmitted &&
            (selector == COAST_SELECTOR || selector == TEXT_ZOOM_SELECTOR))
        check(fault == null && SystemClock.elapsedRealtime() < deadline)
        check(Process.myUid() == expectedUid && activity === knownActivity && activity === readyActivity &&
            closingActivity == null && !activity.isFinishing && inspect(activity))
        val registry = activity.lifecycle as? LifecycleRegistry ?: error("Owned Activity has no LifecycleRegistry")
        val stopping = state == Lifecycle.State.CREATED
        require(stopping || state == Lifecycle.State.RESUMED)
        check(if (stopping) ownerLifecycle == OwnerLifecycle.IDLE else ownerLifecycle == OwnerLifecycle.STOPPED)
        check(registry.currentState == if (stopping) Lifecycle.State.RESUMED else Lifecycle.State.CREATED)
        ownerLifecycle = if (stopping) OwnerLifecycle.STOPPING else OwnerLifecycle.RESUMING
        fun receipt(kind: String) = emit(kind, mapOf("activityToken" to token(activity), "windowToken" to readyToken,
            "syntheticOwnerLifecycle" to true, "lifecycleState" to registry.currentState.name,
            "attached" to activity.window.decorView.isAttachedToWindow,
            "focused" to activity.window.decorView.hasWindowFocus()))
        receipt(if (stopping) "ui-owner-stop-requested" else "ui-owner-resume-requested")
        registry.handleLifecycleEvent(if (stopping) Lifecycle.Event.ON_PAUSE else Lifecycle.Event.ON_START)
        registry.handleLifecycleEvent(if (stopping) Lifecycle.Event.ON_STOP else Lifecycle.Event.ON_RESUME)
        check(registry.currentState == state) { "Owned LifecycleRegistry did not reach the requested state" }
        check(fault == null && SystemClock.elapsedRealtime() < deadline && inspect(activity))
        ownerLifecycle = if (stopping) OwnerLifecycle.STOPPED else OwnerLifecycle.COMPLETE
        receipt(if (stopping) "ui-owner-stopped" else "ui-owner-resumed")
    }

    fun install() {
        check(!installed) { "Duplicate owned observer" }
        check(Looper.myLooper() != Looper.getMainLooper()) { "Owned setup requires the instrumentation worker" }
        nonce = requireNotNull(args.getString("alldocNonce"))
        require(nonce.matches(Regex("[a-f0-9]{32}")))
        selector = requireNotNull(args.getString("class"))
        displayId = requireNotNull(args.getString("alldocDisplayId")).toInt()
        expectedUid = requireNotNull(args.getString("alldocUid")).toInt()
        deadline = requireNotNull(args.getString("alldocDeadlineElapsedMs")).toLong()
        require(displayId > 0 && expectedUid == Process.myUid())
        require(deadline > SystemClock.elapsedRealtime() && deadline - SystemClock.elapsedRealtime() <= 21_000)
        val stat = File("/proc/self/stat").readText()
        birth = stat.substringAfterLast(") ").split(' ')[19].toLong()
        val context = instrumentation.targetContext
        require(context.packageName == "app.smallthingz.alldoc")
        stopFile = File(context.filesDir, "qa-owned-$nonce.stop")
        goFile = File(context.filesDir, "qa-owned-$nonce.go")
        require(!stopFile.exists() && !goFile.exists()) { "Nonce was already used" }
        installed = true
        // This thread never posts to the Activity thread and never signals another process.
        thread(name = "owned-qa-watchdog", isDaemon = true) {
            while (true) {
                val stop = runCatching { stopFile.takeIf { it.isFile && it.length() <= 64 }?.readText() == nonce }.getOrDefault(false)
                if (stop || SystemClock.elapsedRealtime() >= deadline) {
                    // Normal test finally blocks run before the host writes stop. A timeout cannot
                    // guarantee those blocks; the receipt must report cleanup uncertainty.
                    Process.killProcess(Process.myPid())
                    return@thread
                }
                Thread.sleep(20)
            }
        }
        thread(name = "owned-qa-receipts", isDaemon = true) {
            while (true) {
                val receipt = queue.take()
                instrumentation.sendStatus(2, Bundle().apply { putString("stream", "[owned-ui] " + receipt + "\n") })
                deliveredSequence = JSONObject(receipt).getInt("seq")
            }
        }
        val register = Runnable { ActivityLifecycleMonitorRegistry.getInstance().addLifecycleCallback(lifecycle) }
        if (Looper.myLooper() == Looper.getMainLooper()) register.run() else instrumentation.runOnMainSync(register)
        emit("process", mapOf("pid" to Process.myPid(), "uid" to Process.myUid(), "startTicks" to birth,
            "package" to context.packageName, "selector" to selector, "deadlineElapsedMs" to deadline))
    }

    fun testStarted(actual: String) {
        if (!installed) return
        check(!started && actual == selector) { "Owned observer requires exactly one bound test" }
        started = true
        emit("test-started", mapOf("selector" to actual))
    }

    @Synchronized
    fun emit(kind: String, values: Map<String, Any?> = emptyMap()) {
        if (!installed) return
        val json = JSONObject().put("v", 1).put("nonce", nonce).put("seq", sequence.incrementAndGet())
            .put("kind", kind).put("elapsedMs", SystemClock.elapsedRealtime())
            .put("pid", Process.myPid()).put("uid", Process.myUid()).put("startTicks", birth)
            .put("displayId", displayId)
        values.forEach { (key, value) -> json.put(key, value) }
        if (!queue.offer(json.toString())) fault = "Observer receipt queue exhausted"
    }

    fun flushReceipts() {
        val through = sequence.get()
        while (deliveredSequence < through && SystemClock.elapsedRealtime() < deadline) Thread.sleep(1)
    }

    private fun fail(message: String, observation: JSONObject? = null) {
        if (fault == null) {
            fault = message
            emit("ownership-lost", mapOf("reason" to message, "ownership" to observation))
        }
    }

    private val lifecycle = ActivityLifecycleCallback { activity, stage ->
        if (activity.javaClass != expectedActivityClass()) {
            fail("Unexpected Activity in owned instrumentation process")
        } else when (stage) {
            Stage.CREATED -> {
                if (knownActivity != null && knownActivity !== activity) fail("Overlapping created reader Activities")
                knownActivity = activity
            }
            Stage.RESUMED -> {
                if (knownActivity !== activity) fail("Unbound reader Activity resumed")
                if (active != null && active !== activity) fail("Overlapping reader Activities")
                active = activity
                val decor = activity.window.decorView
                decor.viewTreeObserver.addOnWindowFocusChangeListener {
                    // Resolve an owned dialog transfer or normal onPause/close on the Activity queue.
                    decor.post {
                        if (active === activity) {
                            val ownedWindows = mutableListOf<Map<String, Any?>>()
                            val current = inspect(activity, allowOwnedDialog = true, ownedWindowSamples = ownedWindows)
                            if (readyActivity === activity && !current) fail("Owned Activity lost foreground focus",
                                JSONObject(mapOf("activityToken" to token(activity), "windowToken" to decor.windowToken?.toString(),
                                    "expectedWindowToken" to readyToken, "applicationWindowToken" to decor.applicationWindowToken?.toString(),
                                    "attached" to decor.isAttachedToWindow, "shown" to decor.isShown,
                                    "focused" to decor.hasWindowFocus(), "actualDisplayId" to decor.display?.displayId,
                                    "activeActivity" to (active === activity), "knownActivity" to (knownActivity === activity),
                                    "closingActivity" to (closingActivity === activity), "finishing" to activity.isFinishing,
                                    "lifecycleState" to (activity as? androidx.lifecycle.LifecycleOwner)?.lifecycle?.currentState?.name, "ownerLifecycle" to ownerLifecycle.name,
                                    "ownedWindows" to ownedWindows)))
                        }
                    }
                }
                decor.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(view: View) { inspect(activity) }
                    override fun onViewDetachedFromWindow(view: View) {
                        if (active === activity && readyActivity === activity)
                            emit("ui-detached", mapOf("activityToken" to token(activity)))
                    }
                })
                inspect(activity)
            }
            Stage.PAUSED, Stage.STOPPED -> {
                val expectedClose = closingActivity === activity && activity.isFinishing
                if (!expectedClose) fail("Owned Activity paused outside explicit teardown")
                if (active === activity) active = null
                emit("ui-inactive", mapOf("activityToken" to token(activity), "expectedClose" to expectedClose))
            }
            Stage.DESTROYED -> {
                val expectedClose = closingActivity === activity && activity.isFinishing
                if (!expectedClose) fail("Owned Activity destroyed outside explicit teardown")
                if (active === activity) active = null
                emit("ui-destroyed", mapOf("activityToken" to token(activity), "windowToken" to readyToken,
                    "expectedClose" to expectedClose))
                if (readyActivity === activity) {
                    readyActivity = null
                    readyToken = null
                }
                if (knownActivity === activity) knownActivity = null
                if (closingActivity === activity) {
                    closingActivity = null
                    destroyedLatch?.countDown()
                    destroyedLatch = null
                }
            }
            else -> Unit
        }
    }

    private fun token(activity: Activity) = Integer.toHexString(System.identityHashCode(activity))

    /** Activity thread only. Does not recover focus or inspect another process's windows. */
    private fun inspect(
        activity: Activity, allowOwnedDialog: Boolean = false,
        ownedWindowSamples: MutableList<Map<String, Any?>>? = null,
    ): Boolean {
        check(activity.javaClass == expectedActivityClass()) { "Unexpected owned Activity class" }
        val decor = activity.window.decorView
        // RESUMED may precede the initial window attachment; that is pending readiness.
        if (!decor.isAttachedToWindow) return false
        val actualDisplay = decor.display ?: return false
        if (actualDisplay.displayId != displayId) { fail("Reader moved off owned display"); return false }
        if (readyActivity != null && readyActivity !== activity) { fail("Reader replaced before destruction"); return false }
        val lock = activity.getSystemService(KeyguardManager::class.java)
        if (lock.isDeviceLocked || lock.isKeyguardLocked) { fail("Device became locked"); return false }
        fun owns(context: Context): Boolean {
            var current = context
            repeat(16) {
                if (current === activity) return true
                current = (current as? ContextWrapper)?.baseContext ?: return false
            }
            return false
        }
        val focused = decor.hasWindowFocus() || (allowOwnedDialog && decor.applicationWindowToken != null &&
            WindowInspector.getGlobalWindowViews().any { candidate ->
                if (ownedWindowSamples == null) return@any candidate.isAttachedToWindow && candidate.isShown && candidate.hasWindowFocus() &&
                    candidate.display?.displayId == displayId &&
                    (candidate.applicationWindowToken == decor.applicationWindowToken ||
                        (candidate.findViewTreeOnBackPressedDispatcherOwner() as? ComponentDialog)?.context?.let(::owns) == true)
                val attached = candidate.isAttachedToWindow
                val shown = candidate.isShown
                val focused = candidate.hasWindowFocus()
                val actualDisplayId = candidate.display?.displayId
                val sameApplicationToken = candidate.applicationWindowToken == decor.applicationWindowToken
                val dialog = candidate.findViewTreeOnBackPressedDispatcherOwner() as? ComponentDialog
                val contextOwnsActivity = dialog?.context?.let(::owns) == true
                val owned = sameApplicationToken || contextOwnsActivity
                // Reuse this inspection; retain only windows tied to this exact Activity, no content.
                if (owned && ownedWindowSamples != null) ownedWindowSamples += mapOf(
                    "viewToken" to Integer.toHexString(System.identityHashCode(candidate)),
                    "windowToken" to candidate.windowToken?.toString(),
                    "applicationWindowToken" to candidate.applicationWindowToken?.toString(),
                    "dialogClass" to dialog?.javaClass?.name,
                    "dialogToken" to dialog?.let { Integer.toHexString(System.identityHashCode(it)) },
                    "sameApplicationToken" to sameApplicationToken, "contextOwnsActivity" to contextOwnsActivity,
                    "attached" to attached, "shown" to shown, "focused" to focused, "actualDisplayId" to actualDisplayId)
                attached && shown && focused && actualDisplayId == displayId && owned
            })
        if (active !== activity || !decor.isAttachedToWindow || !decor.isShown || !focused) return false
        val window = decor.windowToken?.toString() ?: return false
        if (readyActivity === activity && readyToken != window) { fail("Owned window token changed"); return false }
        if (readyActivity == null) {
            readyActivity = activity
            readyToken = window
            emit("ui-ready", mapOf("activity" to activity.javaClass.name, "activityToken" to token(activity),
                "windowToken" to window, "displayName" to requireNotNull(decor.display).name,
                "resumed" to true, "attached" to true, "focused" to true))
        }
        return true
    }

    /** Existing helper calls this outside the Activity thread, before returning the scenario. */
    fun <A : Activity> awaitReady(scenario: androidx.test.core.app.ActivityScenario<A>) {
        if (!installed) return
        while (SystemClock.elapsedRealtime() < deadline) {
            check(fault == null) { fault ?: "Owned observer failure" }
            var ready = false
            scenario.onActivity { ready = inspect(it) }
            val admitted = runCatching { goFile.takeIf { it.isFile && it.length() <= 64 }?.readText() == nonce }.getOrDefault(false)
            if (ready && admitted) {
                hostAdmitted = true
                return
            }
            Thread.sleep(10)
        }
        error("Owned Activity/readiness deadline expired")
    }


    fun isOwnedInvocation(): Boolean {
        val requested = args.containsKey("alldocDisplayId") || args.containsKey("alldocNonce")
        if (requested) check(installed) { "Owned invocation requires its bound RunListener" }
        return requested
    }

    fun requireOwnedLaunch() {
        check(isOwnedInvocation() && installed)
        check(ServiceLoaderWrapper.loadSingleServiceOrNull(ActivityInvoker::class.java) is OwnedReaderActivityInvoker) {
            "Owned ActivityInvoker service is missing; refusing the library fallback"
        }
    }

    fun startOwnedActivity(intent: Intent, options: Bundle?) {
        check(installed && SystemClock.elapsedRealtime() < deadline)
        check(intent.component?.className == expectedActivityClass().name &&
            intent.component?.packageName == instrumentation.targetContext.packageName)
        check(options != null) { "Owned launch requires explicit display options" }
        // A fresh task on the owned display; never clear/reuse another existing app task.
        val ownedIntent = Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        val ownedOptions = ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle()
        instrumentation.startActivitySync(ownedIntent, ownedOptions)
    }

    /** Direct exact-Activity finish, without AndroidX EmptyActivity or cleanup broadcasts. */
    fun finishOwnedActivity(target: Activity) {
        check(installed && SystemClock.elapsedRealtime() < deadline) { "Owned teardown deadline expired" }
        check(target.javaClass == expectedActivityClass()) { "Refusing foreign Activity teardown" }
        val destroyed = CountDownLatch(1)
        instrumentation.runOnMainSync {
            check(Process.myUid() == expectedUid && target === knownActivity &&
                target.packageName == "app.smallthingz.alldoc")
            check(closingActivity == null) { "Overlapping owned teardown" }
            closingActivity = target
            destroyedLatch = destroyed
            emit("ui-close-requested", mapOf("activityToken" to token(target)))
            target.finish()
        }
        val remaining = deadline - SystemClock.elapsedRealtime()
        check(remaining > 0 && destroyed.await(remaining, TimeUnit.MILLISECONDS)) { "Owned Activity did not destroy before deadline" }
        check(SystemClock.elapsedRealtime() < deadline) { "Owned destruction arrived after deadline" }
        // ActivityScenario performs its usual state observation after this method returns.
    }

    /** Added to the existing per-interaction display check; no injected events are invented. */
    fun verify(activity: Activity) {
        if (!installed) return
        check(SystemClock.elapsedRealtime() < deadline) { "Owned test deadline expired" }
        check(fault == null) { fault ?: "Owned observer failure" }
        check(ownerLifecycle == OwnerLifecycle.IDLE || ownerLifecycle == OwnerLifecycle.COMPLETE) {
            "Ordinary input is unavailable during the synthetic owner stop"
        }
        check(inspect(activity, allowOwnedDialog = true)) { "Owned reader is not resumed, attached and focused" }
        check(hostAdmitted) { "Owned host admission missing" }
    }
}
