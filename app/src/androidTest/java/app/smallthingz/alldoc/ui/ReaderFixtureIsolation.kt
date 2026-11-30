package app.smallthingz.alldoc.ui

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.os.Build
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
import app.smallthingz.alldoc.ReaderTestActivity
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/** Default-display fixture only. Host row hashes are provenance, not locally readable dumpsys proof. */
@android.annotation.SuppressLint("NewApi") // admit() checks API29 before construction/TaskInfo observation.
internal class ReaderFixtureIsolation private constructor(
    private val binding: Binding?, private val before: List<Task>
) {
    private var fixtureId: Int? = null
    private var consumed = false

    fun <T> use(bound: (JSONObject) -> Unit, body: (ActivityScenario<ReaderTestActivity>) -> T): T {
        check(!consumed) { "Fixture admission already consumed" }
        consumed = true
        var failure: Throwable? = null
        try {
            // Repeat after workbook preparation, immediately before ordinary AndroidX launch.
            check(snapshot(binding) == before) { "Fixture admission changed before launch" }
            return launchReaderTestActivity().use { scenario ->
                scenario.onActivity { activity ->
                    requireFreshFixture(activity.taskId, activity.isTaskRoot,
                        activity.componentName.flattenToString(), activity.window.decorView.display?.displayId, before)
                    fixtureId = activity.taskId
                    val tasks = tasks()
                    check(tasks.filter { it.id != activity.taskId } == before) { "Protected Main changed at launch" }
                    val own = tasks.single { it.id == activity.taskId }
                    check(own.component == FIXTURE && own.base == FIXTURE && own.top == FIXTURE &&
                        own.activities == 1 && own.running && own.original == null && own.cleanIntent) {
                        "New fixture task ownership differs"
                    }
                }
                binding?.let { value -> bound(JSONObject().put("schema", 1).put("nonce", value.nonce)
                    .put("bindingSha256", value.sha256).put("fixtureTaskId", checkNotNull(fixtureId))
                    .put("fixtureComponent", FIXTURE).put("fixtureAffinity", AFFINITY)
                    .put("displayId", Display.DEFAULT_DISPLAY).put("rootConfirmed", true)
                    .put("protectedMainTaskIds", JSONArray(value.main.map { it.taskId }.sorted()))) }
                body(scenario)
            } // Existing service-owned FixtureTaskTeardown closes exactly this Reader task.
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            try { verifyReturned() } catch (error: Throwable) {
                if (failure == null) throw error else failure.addSuppressed(error)
            }
        }
    }

    private fun verifyReturned() {
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (true) {
            val current = tasks()
            check(current.filter { it.id != fixtureId } == before) { "Protected Main changed during fixture teardown" }
            val retiring = current.singleOrNull { it.id == fixtureId }
            if (retiring == null) break
            check(retiring.component == FIXTURE && retiring.original == null && retiring.cleanIntent) {
                "Retiring fixture task identity changed"
            }
            check(SystemClock.uptimeMillis() < deadline) { "Scenario close did not retire its exact fixture task" }
            SystemClock.sleep(25)
        }
        check(snapshot(binding) == before) { "Fixture return admission differs" }
        // Exact process/lastActiveTime/full+visible row positions are checked by the host, not AppTask.
    }

    internal data class ProtectedMain(val taskId: Int, val uid: Int, val action: String,
        val data: String, val type: String, val flags: Int)
    internal data class Binding(val nonce: String, val sha256: String, val main: List<ProtectedMain>)
    internal data class Task(val id: Int, val component: String?, val action: String?, val data: String?,
        val type: String?, val flags: Int, val categories: Set<String>?, val cleanIntent: Boolean,
        val base: String?, val top: String?, val original: String?, val activities: Int, val running: Boolean)

    companion object {
        const val EXTRA = "alldocFixtureIsolationBinding"
        const val AFFINITY = "app.smallthingz.alldoc.reader.fixture"
        const val MAIN = "app.smallthingz.alldoc/app.smallthingz.alldoc.MainActivity"
        const val FIXTURE = "app.smallthingz.alldoc/app.smallthingz.alldoc.ReaderTestActivity"
        private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
        private val context get() = instrumentation.targetContext

        fun admit(): ReaderFixtureIsolation {
            val raw = InstrumentationRegistry.getArguments().getString(EXTRA)
            if (raw == null) checkOwnedPdfWindowFixtureAdmission() // Existing no-binding refusal remains strict.
            val binding = raw?.let { parse(it, context.applicationInfo.uid) }
            return ReaderFixtureIsolation(binding, snapshot(binding))
        }

        internal fun parse(raw: String, installedUid: Int): Binding {
            check(raw.toByteArray(Charsets.UTF_8).size in 1..16_384) { "Fixture binding size" }
            val value = JSONObject(raw)
            keys(value, setOf("schema", "nonce", "fixtureAffinity", "protectedMain"))
            check(integer(value, "schema") == 1 && value.getString("fixtureAffinity") == AFFINITY)
            val nonce = value.getString("nonce")
            check(nonce.matches(Regex("[0-9a-f]{32}")))
            val rows = value.getJSONArray("protectedMain")
            check(rows.length() <= 8)
            val main = (0 until rows.length()).map { index ->
                val row = rows.getJSONObject(index)
                keys(row, setOf("taskId", "uid", "component", "baseIntent", "hostFullRowSha256", "hostVisibleRowSha256"))
                val id = integer(row, "taskId")
                val uid = integer(row, "uid")
                check(id > 0 && installedUid > 0 && uid == installedUid && row.getString("component") == MAIN)
                for (key in listOf("hostFullRowSha256", "hostVisibleRowSha256"))
                    check(row.getString(key).matches(Regex("[0-9a-f]{64}")))
                val intent = row.getJSONObject("baseIntent")
                keys(intent, setOf("action", "data", "type", "component", "flags"))
                check(intent.getString("component") == MAIN && intent.getString("action") == Intent.ACTION_VIEW)
                val data = intent.getString("data")
                val type = intent.getString("type")
                val flags = integer(intent, "flags")
                check(data.isNotBlank() && type.isNotBlank() && flags == Intent.FLAG_ACTIVITY_NEW_TASK)
                ProtectedMain(id, uid, Intent.ACTION_VIEW, data, type, flags)
            }
            check(main.map { it.taskId }.distinct().size == main.size)
            return Binding(nonce, MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 255) }, main)
        }

        private fun integer(value: JSONObject, key: String): Int = (value.get(key) as? Int)
            ?: error("Fixture binding $key is not an exact integer")
        private fun keys(value: JSONObject, expected: Set<String>) = check(value.keys().asSequence().toSet() == expected)

        internal fun requireInstalled(reader: ActivityInfo, main: ActivityInfo, helper: ActivityInfo) {
            check(reader.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 &&
                reader.applicationInfo.uid == context.applicationInfo.uid)
            check(reader.packageName == context.packageName && reader.name == ReaderTestActivity::class.java.name)
            check(!reader.exported && reader.launchMode == ActivityInfo.LAUNCH_MULTIPLE &&
                reader.documentLaunchMode == ActivityInfo.DOCUMENT_LAUNCH_NONE &&
                reader.flags and ActivityInfo.FLAG_ALLOW_TASK_REPARENTING == 0 && reader.targetActivity == null)
            check(reader.taskAffinity == AFFINITY && main.taskAffinity == context.packageName && main.taskAffinity != AFFINITY &&
                helper.taskAffinity != AFFINITY) { "Installed fixture affinity is not isolated" }
            check(main.applicationInfo.uid == reader.applicationInfo.uid && main.targetActivity == null &&
                main.packageName == context.packageName && main.name == MainActivity::class.java.name)
            check(helper.flags and ActivityInfo.FLAG_AUTO_REMOVE_FROM_RECENTS != 0)
        }

        private fun snapshot(binding: Binding?): List<Task> {
            check(Build.VERSION.SDK_INT >= 29)
            val args = InstrumentationRegistry.getArguments()
            check(listOf("listener", "alldocDisplayId", "alldocHeadless").none(args::containsKey))
            check(ServiceLoaderWrapper.loadSingleServiceOrNull(ActivityInvoker::class.java) is OwnedReaderActivityInvoker)
            val pm = context.packageManager
            requireInstalled(pm.getActivityInfo(ComponentName(context, ReaderTestActivity::class.java), 0),
                pm.getActivityInfo(ComponentName(context, MainActivity::class.java), 0),
                pm.getActivityInfo(ComponentName(instrumentation.context.packageName,
                    "androidx.test.core.app.InstrumentationActivityInvoker\$EmptyActivity"), 0))
            var idle = false
            instrumentation.runOnMainSync {
                val monitor = ActivityLifecycleMonitorRegistry.getInstance()
                idle = Stage.values().filter { it != Stage.DESTROYED }.all { monitor.getActivitiesInStage(it).isEmpty() }
            }
            check(idle) { "Existing target or test Activity: isolated fixture refused" }
            return tasks().also { requireTasks(it, binding?.main.orEmpty()) }
        }

        private fun tasks(): List<Task> = context.getSystemService(ActivityManager::class.java).appTasks.map { task ->
            val info = checkNotNull(task.taskInfo) { "Unreadable target task" }
            val intent = checkNotNull(info.baseIntent)
            Task(info.taskId, intent.component?.flattenToString(), intent.action, intent.dataString, intent.type,
                intent.flags, intent.categories?.toSet(), intent.clipData == null && intent.selector == null &&
                    intent.identifier == null && (intent.extras?.isEmpty != false) &&
                    (intent.`package` == null || intent.`package` == context.packageName),
                info.baseActivity?.flattenToString(), info.topActivity?.flattenToString(),
                info.origActivity?.flattenToString(), info.numActivities, info.isRunning)
        }

        internal fun requireTasks(tasks: List<Task>, main: List<ProtectedMain>) {
            check(tasks.map { it.id }.distinct().size == tasks.size && tasks.map { it.id }.toSet() == main.map { it.taskId }.toSet()) {
                "Unexpected, missing, duplicate or prior fixture task"
            }
            for (task in tasks) {
                val expected = main.single { it.taskId == task.id }
                check(task.component == MAIN && task.action == expected.action && task.data == expected.data &&
                    task.type == expected.type && task.flags == expected.flags && task.categories.isNullOrEmpty() && task.cleanIntent &&
                    task.base == null && task.top == null && task.original == null && task.activities == 0 && !task.running) {
                    "Target task differs from host-attributed empty Main"
                }
            }
        }

        internal fun requireFreshFixture(id: Int, root: Boolean, component: String, display: Int?, before: List<Task>) {
            check(id > 0 && before.none { it.id == id } && root && component == FIXTURE && display == Display.DEFAULT_DISPLAY) {
                "Fixture did not acquire a fresh default-display root task"
            }
        }
    }
}
