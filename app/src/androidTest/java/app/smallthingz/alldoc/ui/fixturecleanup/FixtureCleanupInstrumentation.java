package app.smallthingz.alldoc.ui.fixturecleanup;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.ComponentName;
import android.content.pm.ApplicationInfo;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import static app.smallthingz.alldoc.ui.fixturecleanup.EmptyFixtureTaskPolicy.require;

/** Plain own-UID instrumentation. No AndroidX finisher, Kotlin runtime, app class or Activity launch. */
@android.annotation.SuppressLint("NewApi") // onStart rejects API<30 before TaskInfo/Intent admission.
public abstract class FixtureCleanupInstrumentation extends Instrumentation {
    public static final class Reader extends FixtureCleanupInstrumentation {
        public Reader() { super(EmptyFixtureTaskPolicy.reader); }
    }
    public static final class AndroidX extends FixtureCleanupInstrumentation {
        public AndroidX() { super(EmptyFixtureTaskPolicy.empty); }
    }
    private final ComponentName expected;
    private Bundle arguments;
    protected FixtureCleanupInstrumentation(ComponentName expected) { this.expected = expected; }

    @Override public void onCreate(Bundle arguments) {
        this.arguments = arguments == null ? new Bundle() : new Bundle(arguments);
        super.onCreate(arguments);
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        result.putString("cleanup.component", expected.flattenToString());
        int code = Activity.RESULT_CANCELED;
        try {
            require(Build.VERSION.SDK_INT >= 30, "Cleanup requires API30+");
            require(arguments.keySet().equals(new HashSet<>(Arrays.asList("alldocCleanupTaskId",
                    "alldocCleanupCallerPackage", "alldocCleanupAdmittedAt"))), "Unexpected cleanup arguments");
            int id = Integer.parseInt(arguments.getString("alldocCleanupTaskId"));
            long admitted = Long.parseLong(arguments.getString("alldocCleanupAdmittedAt"));
            require(id >= 0, "Invalid task identity");
            fresh(admitted);
            require(getTargetContext().getPackageName().equals(expected.getPackageName())
                    && getTargetContext().getApplicationInfo().uid == Process.myUid(), "Wrong cleanup UID/package");
            require((getTargetContext().getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0,
                    "Only debug fixtures may be retired");
            require(getTargetContext().getPackageManager().getActivityInfo(expected, 0).applicationInfo.uid == Process.myUid(),
                    "Fixture component does not belong to this UID");
            String callerPackage = arguments.getString("alldocCleanupCallerPackage");
            require(callerPackage != null && !callerPackage.trim().isEmpty() && !Arrays.asList(
                    EmptyFixtureTaskPolicy.APP, EmptyFixtureTaskPolicy.TEST, "android", "com.android.systemui").contains(callerPackage),
                    "An external caller is required");
            UiAutomation automation = getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
            Caller callerBefore = caller(automation);
            require(callerBefore.owner.equals(callerPackage), "Unexpected caller");
            ActivityManager manager = getTargetContext().getSystemService(ActivityManager.class);
            Map<Integer, Row> before = snapshot(manager);
            Row selected = before.get(id);
            require(selected != null, "Exact fixture task is unavailable");
            EmptyFixtureTaskPolicy.requireEmpty(selected.info, id, expected);
            Map<Integer, List<Object>> other = otherBindings(before, id);
            result.putInt("cleanup.taskId", id);
            result.putString("cleanup.phase", "admitted-empty");
            sendStatus(0, new Bundle(result));

            // All operations stay on this worker; exceptions reach the original terminal receipt.
            fresh(admitted);
            require(callerBefore.equals(caller(automation)), "Caller changed before cleanup");
            Map<Integer, Row> current = snapshot(manager);
            require(otherBindings(current, id).equals(other), "Unrelated task state changed");
            Row exact = current.get(id);
            require(exact != null, "Exact fixture disappeared before request");
            EmptyFixtureTaskPolicy.requireEmpty(exact.task.getTaskInfo(), id, expected);
            result.putString("cleanup.phase", "removal-requested");
            sendStatus(0, new Bundle(result));
            exact.task.finishAndRemoveTask(); // Exactly one request. Never retry or expand selection.

            long deadline = SystemClock.uptimeMillis() + 5000;
            boolean removed = false;
            while (SystemClock.uptimeMillis() < deadline) {
                Map<Integer, Row> after = snapshot(manager);
                require(otherBindings(after, id).equals(other), "Unrelated task state changed after request");
                if (!after.containsKey(id)) { removed = true; break; }
                SystemClock.sleep(25);
            }
            require(removed, "Exact task disappearance unproved; do not retry automatically");
            require(callerBefore.equals(caller(automation)), "Caller preservation unproved; no focus recovery");
            result.putString("cleanup.phase", "removed-and-caller-preserved");
            code = Activity.RESULT_OK;
        } catch (Throwable failure) {
            result.putString("cleanup.error", failure.getClass().getSimpleName() + ": " + failure.getMessage());
        } finally {
            finish(code, result); // Failure preserves partial/uncertain state; no rollback or recovery.
        }
    }

    private static void fresh(long admitted) {
        long age = System.currentTimeMillis() - admitted;
        require(age >= 0 && age <= 30000, "Cleanup admission expired");
    }
    private static final class Row {
        final ActivityManager.AppTask task;
        final ActivityManager.RecentTaskInfo info;
        Row(ActivityManager.AppTask task, ActivityManager.RecentTaskInfo info) { this.task = task; this.info = info; }
    }
    private static Map<Integer, Row> snapshot(ActivityManager manager) {
        Map<Integer, Row> rows = new LinkedHashMap<>();
        for (ActivityManager.AppTask task : manager.getAppTasks()) {
            ActivityManager.RecentTaskInfo info = task.getTaskInfo();
            require(info != null, "Unknown app task; no removal authorized");
            require(rows.put(info.taskId, new Row(task, info)) == null, "Duplicate app task identity");
        }
        return rows;
    }
    private static Map<Integer, List<Object>> otherBindings(Map<Integer, Row> rows, int selected) {
        Map<Integer, List<Object>> result = new LinkedHashMap<>();
        for (Row row : rows.values()) {
            ActivityManager.RecentTaskInfo info = row.info;
            if (info.taskId != selected) result.put(info.taskId, Arrays.asList(info.taskId, info.numActivities,
                    info.isRunning, info.baseActivity, info.topActivity, info.origActivity, info.baseIntent.toUri(0)));
        }
        return result;
    }
    private static final class Caller {
        final String owner;
        final int window;
        final Rect bounds;
        Caller(String owner, int window, Rect bounds) { this.owner = owner; this.window = window; this.bounds = bounds; }
        @Override public boolean equals(Object value) {
            if (!(value instanceof Caller)) return false;
            Caller other = (Caller) value;
            return owner.equals(other.owner) && window == other.window && bounds.equals(other.bounds);
        }
        @Override public int hashCode() { return Objects.hash(owner, window, bounds); }
    }
    @SuppressWarnings("deprecation")
    private static Caller caller(UiAutomation automation) {
        AccessibilityNodeInfo root = automation.getRootInActiveWindow();
        require(root != null, "Caller window unavailable");
        try {
            Rect bounds = new Rect(); root.getBoundsInScreen(bounds);
            require(root.getWindowId() >= 0 && !bounds.isEmpty() && root.getPackageName() != null, "Unknown caller window");
            return new Caller(root.getPackageName().toString(), root.getWindowId(), bounds);
        } finally { root.recycle(); }
    }
}
