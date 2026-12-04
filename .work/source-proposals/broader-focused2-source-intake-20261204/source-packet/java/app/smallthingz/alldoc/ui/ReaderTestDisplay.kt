package app.smallthingz.alldoc.ui

import android.app.Activity
import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.Intent
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.View
import android.view.inspector.WindowInspector
import androidx.activity.ComponentDialog
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.MainActivity
import app.smallthingz.alldoc.ReaderTestActivity

// The controller owns and validates the display lifetime. No argument keeps the ordinary test launch.
private fun requestedTestDisplay(): Int? = InstrumentationRegistry.getArguments().getString("alldocDisplayId")?.let {
    requireNotNull(it.toIntOrNull()?.takeIf { id -> id > 0 }) { "alldocDisplayId must name an owned nondefault display" }
}

internal fun launchReaderTestActivity(doubleFont: Boolean = false): ActivityScenario<ReaderTestActivity> {
    val display = requestedTestDisplay()
    if (display == null && !doubleFont) return ActivityScenario.launch(ReaderTestActivity::class.java)
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val intent = Intent(context, ReaderTestActivity::class.java).apply {
        if (doubleFont) putExtra(ReaderTestActivity.EXTRA_DOUBLE_FONT, true)
    }
    if (display == null) return ActivityScenario.launch(intent)
    val ordinaryDisplay = ReaderFixtureActivityScope.requestedDisplay() != null
    if (!ordinaryDisplay) OwnedReaderObserver.requireOwnedLaunch()
    require(context.packageManager.hasSystemFeature(PackageManager.FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS))
    require(context.getSystemService(DisplayManager::class.java).getDisplay(display) != null) { "Test display no longer exists" }
    if (Build.VERSION.SDK_INT >= 29) require(context.getSystemService(ActivityManager::class.java).isActivityStartAllowedOnDisplay(context, display, intent)) {
        "Test activity cannot launch on the requested display"
    }
    val scenario = ActivityScenario.launch<ReaderTestActivity>(intent, ActivityOptions.makeBasic().setLaunchDisplayId(display).toBundle())
    try {
        if (!ordinaryDisplay) OwnedReaderObserver.awaitReady(scenario)
        scenario.onActivity { it.verifyTestDisplay() }
    }
    catch (failure: Throwable) {
        try { scenario.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
        throw failure
    }
    return scenario
}

/** The two bound Chrome cases exercise the real production Activity on the admitted display. */
internal fun launchOwnedMainReaderActivity(): ActivityScenario<MainActivity> {
    OwnedReaderObserver.requireOwnedLaunch()
    check(OwnedReaderObserver.expectedActivityClass() == MainActivity::class.java)
    val display = requireNotNull(requestedTestDisplay()) { "MainActivity QA requires an explicit owned display" }
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    require(context.packageManager.hasSystemFeature(PackageManager.FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS))
    require(context.getSystemService(DisplayManager::class.java).getDisplay(display) != null) { "Test display no longer exists" }
    val intent = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_MAIN)
    if (Build.VERSION.SDK_INT >= 29) require(context.getSystemService(ActivityManager::class.java).isActivityStartAllowedOnDisplay(context, display, intent)) {
        "MainActivity cannot launch on the requested display"
    }
    val scenario = ActivityScenario.launch<MainActivity>(intent, ActivityOptions.makeBasic().setLaunchDisplayId(display).toBundle())
    try {
        OwnedReaderObserver.awaitReady(scenario)
        scenario.onActivity { it.verifyTestDisplay() }
    } catch (failure: Throwable) {
        try { scenario.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
        throw failure
    }
    return scenario
}

internal fun Activity.verifyTestDisplay() {
    if (ReaderFixtureActivityScope.requestedDisplay() == null) OwnedReaderObserver.verify(this)
    requestedTestDisplay()?.let { expected ->
        check(window.decorView.display?.displayId == expected) { "Test activity is not on its owned display" }
    }
}

/** Call on the Activity thread. Only inspect this Activity's windows, never system accessibility. */
internal fun Activity.testViewWindows(includeDialogs: Boolean = false): List<View> {
    verifyTestDisplay()
    val host = window.decorView
    val token = host.applicationWindowToken ?: return emptyList()
    val activity = this
    fun owns(context: Context): Boolean {
        var current = context
        repeat(16) {
            if (current === activity) return true
            current = (current as? ContextWrapper)?.baseContext ?: return false
        }
        return false
    }
    return if (includeDialogs) {
        check(Build.VERSION.SDK_INT >= 29) { "Process-local dialog inspection requires Android 10" }
        WindowInspector.getGlobalWindowViews().filter {
            it.isShown && it.display?.displayId == host.display?.displayId &&
                (it.applicationWindowToken == token ||
                    (it.findViewTreeOnBackPressedDispatcherOwner() as? ComponentDialog)?.context?.let(::owns) == true)
        }
    } else listOf(host)
}
