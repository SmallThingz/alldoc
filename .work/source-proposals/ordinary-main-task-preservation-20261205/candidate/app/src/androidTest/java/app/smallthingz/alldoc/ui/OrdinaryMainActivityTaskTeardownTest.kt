package app.smallthingz.alldoc.ui

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import app.smallthingz.alldoc.ui.OrdinaryMainActivityScope.RootState
import app.smallthingz.alldoc.ui.OrdinaryMainActivityScope.TaskPublication
import app.smallthingz.alldoc.ui.OrdinaryMainActivityScope.TeardownAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 30)
class OrdinaryMainActivityTaskTeardownTest {
    private val main = ComponentName("app.smallthingz.alldoc", "app.smallthingz.alldoc.MainActivity")
    private val taskId = 42
    private val token = "ordinary-teardown-regression"

    private fun descriptor() = ActivityManager.RecentTaskInfo().apply {
        taskId = this@OrdinaryMainActivityTaskTeardownTest.taskId
        baseIntent = Intent(Intent.ACTION_MAIN).setComponent(main).setIdentifier(token)
        numActivities = 1
        isRunning = true
        baseActivity = main
        topActivity = main
    }

    private fun action(info: ActivityManager.RecentTaskInfo?, root: RootState, freshUnpublished: Boolean = false) =
        OrdinaryMainActivityScope.teardownAction(info, taskId, main, token, root, freshUnpublished)

    @Test fun onlyProvenPrepublicationAllowsDirectRemovalWithoutDescriptor() {
        assertEquals(TeardownAction.REMOVE_TASK, action(null, RootState.LIVE, freshUnpublished = true))
        assertEquals(TeardownAction.FINISH_ACTIVITY, action(null, RootState.LIVE))
    }

    @Test fun conflictThenAbsenceCannotReopenPrepublicationRemoval() {
        val publication = TaskPublication()
        val conflict = descriptor().apply { baseIntent.identifier = "another-owner" }
        assertThrows(IllegalStateException::class.java) {
            action(conflict, RootState.LIVE, publication.observe(hasSameId = true, uncertain = false))
        }
        assertEquals(TeardownAction.FINISH_ACTIVITY,
            action(null, RootState.LIVE, publication.observe(hasSameId = false, uncertain = false)))
    }

    @Test fun uncertaintyThenAbsenceCannotReopenPrepublicationRemoval() {
        for (hasSameId in listOf(false, true)) {
            val publication = TaskPublication()
            assertEquals(TeardownAction.REMOVE_TASK,
                action(null, RootState.LIVE, publication.observe(hasSameId = false, uncertain = false)))
            assertEquals(TeardownAction.FINISH_ACTIVITY,
                action(null, RootState.LIVE, publication.observe(hasSameId, uncertain = true)))
            assertEquals(TeardownAction.FINISH_ACTIVITY,
                action(null, RootState.LIVE, publication.observe(hasSameId = false, uncertain = false)))
        }
    }

    @Test fun liveRootUsesActivityOnlyFinishUnlessExclusivityIsProven() {
        val info = descriptor()
        assertEquals(TeardownAction.REMOVE_TASK, action(info, RootState.LIVE))
        assertEquals(TeardownAction.FINISH_ACTIVITY, action(null, RootState.LIVE))
        info.numActivities = 2
        assertEquals(TeardownAction.FINISH_ACTIVITY, action(info, RootState.LIVE))
        assertEquals(TeardownAction.WAIT, action(info, RootState.DESTROYED))
        info.numActivities = 1
        info.topActivity = null
        assertEquals(TeardownAction.FINISH_ACTIVITY, action(info, RootState.LIVE))
    }

    @Test fun publishedIdentityMismatchFailsBeforeAnyTeardownAction() {
        val other = ComponentName(main.packageName, "app.smallthingz.alldoc.ReaderTestActivity")
        val changes: List<(ActivityManager.RecentTaskInfo) -> Unit> = listOf(
            { it.baseIntent.identifier = "another-owner" },
            { it.baseIntent.component = other },
            { it.baseIntent.action = Intent.ACTION_VIEW },
            { it.baseActivity = other },
            { it.topActivity = other },
            { it.origActivity = other },
        )
        for (change in changes) {
            val info = descriptor().also(change)
            for (root in RootState.values()) {
                assertThrows(IllegalStateException::class.java) { action(info, root) }
            }
        }
    }

    @Test fun pendingFinishWaitsAndFallbackRequiresExactEmptyNonrunningTask() {
        val info = descriptor()
        assertEquals(TeardownAction.WAIT, action(info, RootState.FINISHING))
        assertEquals(TeardownAction.WAIT, action(null, RootState.FINISHING, freshUnpublished = true))
        assertEquals(TeardownAction.WAIT, action(info, RootState.DESTROYED))
        info.numActivities = 0
        info.baseActivity = null
        info.topActivity = null
        assertEquals(TeardownAction.WAIT, action(info, RootState.DESTROYED))
        info.isRunning = false
        assertEquals(TeardownAction.WAIT, action(info, RootState.FINISHING))
        assertEquals(TeardownAction.REMOVE_TASK, action(info, RootState.DESTROYED))
        assertEquals(TeardownAction.WAIT, action(null, RootState.DESTROYED))
    }
}
