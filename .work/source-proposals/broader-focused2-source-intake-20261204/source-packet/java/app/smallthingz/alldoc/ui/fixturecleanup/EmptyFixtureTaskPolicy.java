package app.smallthingz.alldoc.ui.fixturecleanup;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Intent;
import java.util.Collections;

/** Android SDK/Java only: self-targeted test APK does not carry the app's Kotlin runtime. */
@android.annotation.SuppressLint("NewApi") // Both maintenance entries require API30+.
public final class EmptyFixtureTaskPolicy {
    public static final String APP = "app.smallthingz.alldoc";
    public static final String TEST = "app.smallthingz.alldoc.test";
    public static final ComponentName reader = new ComponentName(APP, APP + ".ReaderTestActivity");
    public static final ComponentName empty = new ComponentName(TEST,
            "androidx.test.core.app.InstrumentationActivityInvoker$EmptyActivity");
    private EmptyFixtureTaskPolicy() {}

    static void require(boolean value, String message) {
        if (!value) throw new IllegalStateException(message);
    }

    public static void requireEmpty(ActivityManager.RecentTaskInfo task, int id, ComponentName component) {
        require(reader.equals(component) || empty.equals(component), "Not an admitted debug fixture component");
        require(task != null, "Task descriptor unavailable");
        require(id >= 0 && task.taskId == id, "Task identity changed");
        require(task.numActivities == 0 && !task.isRunning && task.baseActivity == null && task.topActivity == null,
                "Only an exactly empty, nonrunning fixture task may be retired");
        require(task.origActivity == null, "Activity aliases are not admitted");
        Intent intent = task.baseIntent;
        int flags = reader.equals(component) ? Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK
                : Intent.FLAG_ACTIVITY_NEW_TASK;
        require(intent != null && component.equals(intent.getComponent()) && Intent.ACTION_MAIN.equals(intent.getAction())
                && Collections.singleton(Intent.CATEGORY_LAUNCHER).equals(intent.getCategories())
                && intent.getFlags() == flags && (intent.getPackage() == null || component.getPackageName().equals(intent.getPackage()))
                && intent.getData() == null && intent.getType() == null && intent.getClipData() == null
                && intent.getSelector() == null && intent.getIdentifier() == null
                && (intent.getExtras() == null || intent.getExtras().isEmpty()),
                "Fixture root intent no longer matches the reviewed empty-task identity");
    }
}
