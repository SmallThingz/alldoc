package app.smallthingz.alldoc.ui.fixturecleanup

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 30)
class EmptyFixtureTaskPolicyTest {
    private fun descriptor(component: ComponentName) = ActivityManager.RecentTaskInfo().apply {
        taskId = 42
        numActivities = 0
        isRunning = false
        baseActivity = null
        topActivity = null
        origActivity = null
        baseIntent = Intent(Intent.ACTION_MAIN).setComponent(component).addCategory(Intent.CATEGORY_LAUNCHER)
            .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                if (component == EmptyFixtureTaskPolicy.reader) Intent.FLAG_ACTIVITY_CLEAR_TASK else 0)
    }

    @Test fun exactEmptyDebugReaderAndAndroidXHelperAreEligible() {
        for (component in listOf(EmptyFixtureTaskPolicy.reader, EmptyFixtureTaskPolicy.empty))
            EmptyFixtureTaskPolicy.requireEmpty(descriptor(component), 42, component)
    }

    @Test fun missingChangedOrLiveTasksAreNeverEligible() {
        val component = EmptyFixtureTaskPolicy.reader
        assertThrows(IllegalStateException::class.java) { EmptyFixtureTaskPolicy.requireEmpty(null, 42, component) }
        val changes: List<(ActivityManager.RecentTaskInfo) -> Unit> = listOf(
            { it.taskId = 43 }, { it.numActivities = 1 }, { it.isRunning = true },
            { it.baseActivity = component }, { it.topActivity = component }, { it.origActivity = component },
            { it.baseIntent.component = ComponentName(EmptyFixtureTaskPolicy.APP, "app.smallthingz.alldoc.MainActivity") },
            { it.baseIntent.component = ComponentName(EmptyFixtureTaskPolicy.APP, "app.smallthingz.alldoc.ReaderActivity") },
            { it.baseIntent.data = Uri.parse("content://fixture/document") },
            { it.baseIntent.putExtra("document", "fixture") }, { it.baseIntent.identifier = "another-owner" },
            { it.baseIntent.flags = 0 }, { it.baseIntent.removeCategory(Intent.CATEGORY_LAUNCHER) },
        )
        for (change in changes) assertThrows(IllegalStateException::class.java) {
            EmptyFixtureTaskPolicy.requireEmpty(descriptor(component).also(change), 42, component)
        }
        assertThrows(IllegalStateException::class.java) {
            val user = ComponentName(EmptyFixtureTaskPolicy.APP, "app.smallthingz.alldoc.MainActivity")
            EmptyFixtureTaskPolicy.requireEmpty(descriptor(user), 42, user)
        }
    }
}
