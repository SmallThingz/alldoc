package app.smallthingz.alldoc.ui

import android.app.ActivityManager
import android.content.Intent
import android.content.ComponentName
import android.content.pm.ActivityInfo
import androidx.lifecycle.Lifecycle
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 30)
class FixtureTaskTeardownTest {
    @Test fun closingAndRecreatedDebugFixtureRemoveTheirFreshTask() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val manager = context.getSystemService(ActivityManager::class.java)
        val helper = ComponentName(instrumentation.context.packageName,
            "androidx.test.core.app.InstrumentationActivityInvoker\$EmptyActivity")
        val helperInfo = instrumentation.context.packageManager.getActivityInfo(helper, 0)
        check(helperInfo.flags and ActivityInfo.FLAG_AUTO_REMOVE_FROM_RECENTS != 0) {
            "The installed test APK must retire completed AndroidX helper tasks"
        }
        // No automatic preflight cleanup. Parent must bind fresh caller and both packages' absence.
        check(manager.appTasks.isEmpty()) { "Existing target task: regression launch refused" }
        for (recreate in listOf(false, true)) {
            var id = -1
            val intent = Intent(context, ReaderTestActivity::class.java).setAction(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
            ActivityScenario.launch<ReaderTestActivity>(intent).use { scenario ->
                scenario.onActivity { activity -> check(activity.isTaskRoot); id = activity.taskId }
                // Exercise the same AndroidX helper-producing lifecycle path as HeaderOnlyFind.
                scenario.moveToState(Lifecycle.State.CREATED)
                scenario.moveToState(Lifecycle.State.RESUMED)
                scenario.onActivity { activity -> check(activity.taskId == id && activity.isTaskRoot) }
                if (recreate) {
                    scenario.recreate()
                    scenario.onActivity { activity -> check(activity.taskId == id && activity.isTaskRoot) }
                }
            }
            val deadline = SystemClock.uptimeMillis() + 5_000
            while (manager.appTasks.isNotEmpty() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(25)
            assertTrue("Scenario close must retire its exact debug task", manager.appTasks.isEmpty())
            check(id >= 0)
        }
        // The parent must still verify activities AND recent-task absence for the test UID,
        // plus exact caller restoration; target appTasks cannot see that UID. No inferred PASS.
    }

    @Test fun closingAlreadyRetiringDebugFixtureAcceptsItsAbsentTask() {
        val args = InstrumentationRegistry.getArguments()
        check(listOf("alldocNonce", "alldocDisplayId", "markupDisplayId").none(args::containsKey))
        check(!OwnedReaderObserver.isOwnedInvocation())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = context.getSystemService(ActivityManager::class.java)
        check(manager.appTasks.isEmpty()) { "Existing target task: regression launch refused" }

        val scenario = launchReaderTestActivity()
        scenario.use {
            var failure: Throwable? = null
            scenario.onActivity { activity ->
                try {
                    val taskId = activity.taskId
                    check(!activity.isFinishing && activity.isTaskRoot && taskId >= 0)
                    check(activity.window.decorView.display?.displayId == android.view.Display.DEFAULT_DISPLAY)
                    // Positive control: strict teardown validates and removes the existing exact task.
                    FixtureTaskTeardown.finishScenarioFixtureOnMain(activity)

                    // Repeat within this Main turn, before the local destroy callback can run.
                    check(activity.isFinishing && !activity.isDestroyed &&
                        activity.isTaskRoot && activity.taskId == taskId)
                    check(manager.appTasks.none { checkNotNull(it.taskInfo).taskId == taskId }) {
                        "Regression requires the exact task row to be gone before destruction"
                    }
                    FixtureTaskTeardown.finishScenarioFixtureOnMain(activity)
                } catch (caught: Throwable) {
                    failure = caught
                }
            }
            failure?.let { throw it }
        }
        assertEquals(Lifecycle.State.DESTROYED, scenario.state)
        assertTrue("Scenario close must leave target tasks empty", manager.appTasks.isEmpty())
    }

    @Test fun isolationBindingRejectsUnboundOrAmbiguousMainIdentity() {
        val uid = InstrumentationRegistry.getInstrumentation().targetContext.applicationInfo.uid
        val original = binding(uid)
        val parsed = ReaderFixtureIsolation.parse(original.toString(), uid)
        assertEquals(listOf(40116), parsed.main.map { it.taskId })
        assertEquals(MessageDigest.getInstance("SHA-256").digest(original.toString().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }, parsed.sha256)
        for (mutate in listOf<(JSONObject) -> Unit>(
            { it.put("fixtureAffinity", "app.smallthingz.alldoc") },
            { it.put("nonce", "not-fresh-hex") },
            { it.getJSONArray("protectedMain").put(it.getJSONArray("protectedMain").getJSONObject(0)) },
            { it.getJSONArray("protectedMain").getJSONObject(0).put("uid", uid + 1) },
            { it.getJSONArray("protectedMain").getJSONObject(0).remove("hostFullRowSha256") },
            { it.getJSONArray("protectedMain").getJSONObject(0).put("hostVisibleRowSha256", "bad") },
            { it.getJSONArray("protectedMain").getJSONObject(0).put("taskId", "40116") },
            { it.getJSONArray("protectedMain").getJSONObject(0).getJSONObject("baseIntent").put("component", ReaderFixtureIsolation.FIXTURE) },
            { it.getJSONArray("protectedMain").getJSONObject(0).getJSONObject("baseIntent").put("flags", Intent.FLAG_ACTIVITY_CLEAR_TASK) }
        )) {
            val changed = JSONObject(original.toString()).also(mutate)
            refused { ReaderFixtureIsolation.parse(changed.toString(), uid) }
        }
        assertTrue(ReaderFixtureIsolation.parse(binding(uid).put("protectedMain", JSONArray()).toString(), uid).main.isEmpty())
    }

    @Test fun isolationRejectsLiveChangedUnknownAndOldFixtureTasks() {
        val uid = InstrumentationRegistry.getInstrumentation().targetContext.applicationInfo.uid
        val main = ReaderFixtureIsolation.parse(binding(uid).toString(), uid).main
        val empty = emptyMain()
        ReaderFixtureIsolation.requireTasks(listOf(empty), main)
        ReaderFixtureIsolation.requireTasks(emptyList(), emptyList())
        for (changed in listOf(empty.copy(activities = 1), empty.copy(running = true),
            empty.copy(base = ReaderFixtureIsolation.MAIN), empty.copy(top = ReaderFixtureIsolation.MAIN),
            empty.copy(original = ReaderFixtureIsolation.MAIN), empty.copy(component = ReaderFixtureIsolation.FIXTURE),
            empty.copy(component = "unattributed/Activity"), empty.copy(data = "file:///changed.xlsx"),
            empty.copy(type = "application/pdf"), empty.copy(flags = 0),
            empty.copy(categories = setOf(Intent.CATEGORY_LAUNCHER)), empty.copy(cleanIntent = false))) {
            refused { ReaderFixtureIsolation.requireTasks(listOf(changed), main) }
        }
        refused { ReaderFixtureIsolation.requireTasks(emptyList(), main) }
        refused { ReaderFixtureIsolation.requireTasks(listOf(empty), emptyList()) }
        refused { ReaderFixtureIsolation.requireTasks(listOf(empty, empty), main) }
        refused { ReaderFixtureIsolation.requireTasks(listOf(empty, empty.copy(id = 40117)), main) }
        // Fresh early admission does not authorize a newly arrived task at the launch recheck.
        ReaderFixtureIsolation.requireTasks(emptyList(), emptyList())
        refused { ReaderFixtureIsolation.requireTasks(listOf(empty.copy(component = ReaderFixtureIsolation.FIXTURE)), emptyList()) }
    }

    @Test fun installedFixtureIsolationRejectsSharedAffinityAndUnsafeManifest() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val pm = context.packageManager
        val reader = pm.getActivityInfo(ComponentName(context, ReaderTestActivity::class.java), 0)
        val main = pm.getActivityInfo(ComponentName(context.packageName, "app.smallthingz.alldoc.MainActivity"), 0)
        val helper = pm.getActivityInfo(ComponentName(instrumentation.context.packageName,
            "androidx.test.core.app.InstrumentationActivityInvoker\$EmptyActivity"), 0)
        ReaderFixtureIsolation.requireInstalled(reader, main, helper)
        for (mutate in listOf<(ActivityInfo) -> Unit>(
            { it.taskAffinity = main.taskAffinity }, { it.taskAffinity = null },
            { it.exported = true }, { it.launchMode = ActivityInfo.LAUNCH_SINGLE_TASK },
            { it.documentLaunchMode = ActivityInfo.DOCUMENT_LAUNCH_INTO_EXISTING },
            { it.flags = it.flags or ActivityInfo.FLAG_ALLOW_TASK_REPARENTING },
            { it.targetActivity = "app.smallthingz.alldoc.MainActivity" }
        )) refused { ReaderFixtureIsolation.requireInstalled(ActivityInfo(reader).also(mutate), main, helper) }
        refused { ReaderFixtureIsolation.requireInstalled(reader, main,
            ActivityInfo(helper).apply { taskAffinity = ReaderFixtureIsolation.AFFINITY }) }
    }

    @Test fun fixtureIdentityRejectsReusedTaskWrongRootComponentAndDisplay() {
        val before = listOf(emptyMain())
        ReaderFixtureIsolation.requireFreshFixture(40117, true, ReaderFixtureIsolation.FIXTURE, 0, before)
        refused { ReaderFixtureIsolation.requireFreshFixture(40116, true, ReaderFixtureIsolation.FIXTURE, 0, before) }
        refused { ReaderFixtureIsolation.requireFreshFixture(40117, false, ReaderFixtureIsolation.FIXTURE, 0, before) }
        refused { ReaderFixtureIsolation.requireFreshFixture(40117, true, ReaderFixtureIsolation.MAIN, 0, before) }
        refused { ReaderFixtureIsolation.requireFreshFixture(40117, true, ReaderFixtureIsolation.FIXTURE, 1, before) }
        refused { ReaderFixtureIsolation.requireFreshFixture(40117, true, ReaderFixtureIsolation.FIXTURE, null, before) }
    }

    @Test fun isolatedFreshFixtureClosesAndRecreatesWithoutPreexistingTargetTask() {
        check(!InstrumentationRegistry.getArguments().containsKey(ReaderFixtureIsolation.EXTRA))
        isolationLifecycle(expectProtected = false)
    }

    @Test fun isolatedFixturePreservesHostBoundEmptyMainAcrossCloseAndRecreate() {
        // Explicit future physical selector; a generic suite without fresh host proof cannot qualify it.
        assumeTrue(InstrumentationRegistry.getArguments().containsKey(ReaderFixtureIsolation.EXTRA))
        val raw = checkNotNull(InstrumentationRegistry.getArguments().getString(ReaderFixtureIsolation.EXTRA))
        val uid = InstrumentationRegistry.getInstrumentation().targetContext.applicationInfo.uid
        check(ReaderFixtureIsolation.parse(raw, uid).main.isNotEmpty())
        isolationLifecycle(expectProtected = true)
        // Host still must assert exact full/visible Main blocks/process/order and caller/foreign state.
    }

    private fun isolationLifecycle(expectProtected: Boolean) {
        val seen = mutableSetOf<Int>()
        for (recreate in listOf(false, true)) {
            val isolation = ReaderFixtureIsolation.admit()
            var evidence: JSONObject? = null
            isolation.use({ evidence = it }) { scenario ->
                var id = -1
                scenario.onActivity { activity ->
                    id = activity.taskId
                    check(seen.add(id) && activity.isTaskRoot && activity.window.decorView.display?.displayId == 0)
                }
                scenario.moveToState(Lifecycle.State.CREATED)
                scenario.moveToState(Lifecycle.State.RESUMED)
                if (recreate) scenario.recreate()
                scenario.onActivity { check(it.taskId == id && it.isTaskRoot) }
            }
            assertEquals(expectProtected, evidence != null)
            evidence?.let { check(it.getJSONArray("protectedMainTaskIds").length() > 0 && it.getBoolean("rootConfirmed")) }
            refused { isolation.use({}) { fail("Consumed admission must not launch") } }
        }
    }

    private fun emptyMain() = ReaderFixtureIsolation.Task(40116, ReaderFixtureIsolation.MAIN,
        Intent.ACTION_VIEW, "file:///storage/emulated/0/Download/fixture.xlsx",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", Intent.FLAG_ACTIVITY_NEW_TASK,
        null, true, null, null, null, 0, false)

    private fun binding(uid: Int): JSONObject = JSONObject().put("schema", 1).put("nonce", "a".repeat(32))
        .put("fixtureAffinity", ReaderFixtureIsolation.AFFINITY).put("protectedMain", JSONArray().put(JSONObject()
            .put("taskId", 40116).put("uid", uid).put("component", ReaderFixtureIsolation.MAIN)
            .put("hostFullRowSha256", "b".repeat(64)).put("hostVisibleRowSha256", "c".repeat(64))
            .put("baseIntent", JSONObject().put("action", Intent.ACTION_VIEW)
                .put("data", emptyMain().data).put("type", emptyMain().type)
                .put("component", ReaderFixtureIsolation.MAIN).put("flags", Intent.FLAG_ACTIVITY_NEW_TASK))))

    private fun refused(action: () -> Unit) {
        try { action() } catch (_: IllegalStateException) { return } catch (_: org.json.JSONException) { return }
        fail("Expected fixture ownership rejection")
    }

}
