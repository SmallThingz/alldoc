package androidx.test.core.app

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import androidx.test.internal.platform.app.ActivityInvoker
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ui.OrdinaryMainActivityScope
import app.smallthingz.alldoc.ui.OwnedReaderObserver
import app.smallthingz.alldoc.ui.OacpActivityDisplayScope
import app.smallthingz.alldoc.ui.ReaderActivityDisplayScope
import app.smallthingz.alldoc.ui.ReaderFixtureActivityScope
import app.smallthingz.alldoc.ui.FixtureTaskTeardown

/** AndroidX's supported service-loading interface; ordinary tests retain the library implementation. */
class OwnedReaderActivityInvoker : ActivityInvoker {
    private val ordinary by lazy { InstrumentationActivityInvoker() }
    private val fixture = ReaderFixtureActivityScope()
    private fun ordinaryOnly() {
        check(!OrdinaryMainActivityScope.active && !ReaderActivityDisplayScope.active && !OacpActivityDisplayScope.active && !fixture.active) { "This display-scoped test does not request surrogate Activity lifecycle operations" }
        check(!OwnedReaderObserver.isOwnedInvocation()) { "This owned case does not admit lifecycle recovery or surrogate Activities" }
    }
    override fun getIntentForActivity(activityClass: Class<out Activity>): Intent {
        if (OacpActivityDisplayScope.active) {
            check(activityClass == app.smallthingz.alldoc.oacp.DocumentCapabilityActivity::class.java)
            return Intent(InstrumentationRegistry.getInstrumentation().targetContext, activityClass)
        }
        if (ReaderActivityDisplayScope.active) {
            check(activityClass == app.smallthingz.alldoc.MainActivity::class.java)
            return Intent(InstrumentationRegistry.getInstrumentation().targetContext, activityClass)
        }
        if (ReaderFixtureActivityScope.requestedDisplay() != null && activityClass == app.smallthingz.alldoc.ReaderTestActivity::class.java)
            return Intent(InstrumentationRegistry.getInstrumentation().targetContext, activityClass)
        if (OrdinaryMainActivityScope.active) {
            check(activityClass == app.smallthingz.alldoc.MainActivity::class.java)
            return Intent(InstrumentationRegistry.getInstrumentation().targetContext, activityClass)
        }
        if (!OwnedReaderObserver.isOwnedInvocation()) return ordinary.getIntentForActivity(activityClass)
        check(activityClass == OwnedReaderObserver.expectedActivityClass())
        return Intent(InstrumentationRegistry.getInstrumentation().targetContext, activityClass)
    }
    override fun startActivity(intent: Intent, options: Bundle?) {
        if (OacpActivityDisplayScope.active) OacpActivityDisplayScope.start(intent, options)
        else if (ReaderActivityDisplayScope.active) ReaderActivityDisplayScope.start(intent, options)
        else if (fixture.accepts(intent)) fixture.start(intent, options)
        else if (OwnedReaderObserver.isOwnedInvocation()) OwnedReaderObserver.startOwnedActivity(intent, options)
        else if (OrdinaryMainActivityScope.active)
            OrdinaryMainActivityScope.start(intent, options) { ordinary.startActivity(intent, options) }
        else ordinary.startActivity(intent, options)
    }
    override fun startActivity(intent: Intent) = startActivity(intent, null)
    override fun finishActivity(activity: Activity) {
        if (OacpActivityDisplayScope.active) OacpActivityDisplayScope.finish(activity)
        else if (ReaderActivityDisplayScope.active) ReaderActivityDisplayScope.finish(activity)
        else if (fixture.owns(activity)) fixture.finish(activity)
        else if (OwnedReaderObserver.isOwnedInvocation()) OwnedReaderObserver.finishOwnedActivity(activity)
        else if (OrdinaryMainActivityScope.active) OrdinaryMainActivityScope.finish(activity)
        else if (android.os.Build.VERSION.SDK_INT >= 29 &&
            activity.javaClass == app.smallthingz.alldoc.ReaderTestActivity::class.java)
            FixtureTaskTeardown.finishScenarioFixture(activity)
        else ordinary.finishActivity(activity)
    }
    override fun startActivityForResult(intent: Intent, options: Bundle?) { ordinaryOnly(); ordinary.startActivityForResult(intent, options) }
    override fun startActivityForResult(intent: Intent) { ordinaryOnly(); ordinary.startActivityForResult(intent) }
    override fun getActivityResult(): Instrumentation.ActivityResult { ordinaryOnly(); return ordinary.getActivityResult() }
    override fun resumeActivity(activity: Activity) {
        if (ReaderActivityDisplayScope.active) ReaderActivityDisplayScope.resume(activity)
        else if (fixture.owns(activity)) fixture.resume(activity)
        else { ordinaryOnly(); ordinary.resumeActivity(activity) }
    }
    override fun pauseActivity(activity: Activity) { ordinaryOnly(); ordinary.pauseActivity(activity) }
    override fun stopActivity(activity: Activity) {
        if (ReaderActivityDisplayScope.active) ReaderActivityDisplayScope.stop(activity)
        else if (fixture.owns(activity)) fixture.stop(activity)
        else { ordinaryOnly(); ordinary.stopActivity(activity) }
    }
    override fun recreateActivity(activity: Activity) {
        if (OacpActivityDisplayScope.active) OacpActivityDisplayScope.recreate(activity)
        else if (ReaderActivityDisplayScope.active) ReaderActivityDisplayScope.recreate(activity)
        else if (fixture.owns(activity)) fixture.recreate(activity)
        else if (OrdinaryMainActivityScope.active)
            OrdinaryMainActivityScope.recreate(activity) { ordinary.recreateActivity(activity) }
        else { ordinaryOnly(); ordinary.recreateActivity(activity) }
    }
}

