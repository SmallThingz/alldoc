// SPDX-License-Identifier: Apache-2.0
package io.smallthingz.alldoc.qualification;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.NativeActivity;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry;
import androidx.test.runner.lifecycle.Stage;
import java.util.Collection;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

/** Existing runner, already-admitted Activity only. No launch, navigation, input,
 * lifecycle mutation, fixture, polling, file access or replacement observer pump.
 */
@RunWith(AndroidJUnit4.class)
public final class ReaderGeometryInstrumentationTest {
    @Test(timeout = 10000)
    public void readsAlreadyMountedMigrationReader() throws Exception {
        Instrumentation runner = InstrumentationRegistry.getInstrumentation();
        JSONObject receipt = ReaderGeometryTarget.read(runner.getTargetContext().getPackageName(),
                runner.getContext().getPackageName(), new Callable<JSONObject>() {
            @Override public JSONObject call() throws Exception {
                return observe(runner);
            }
        });
        Bundle status = new Bundle();
        status.putString("alldoc.reader.geometry", receipt.toString());
        runner.sendStatus(0, status); // observation only; not proof of pixels, input or APK provenance
    }

    private static JSONObject observe(Instrumentation runner) throws Exception {
        // Validate package selection before arguments, Activity enumeration or JNI/UI observation.
        Bundle args = InstrumentationRegistry.getArguments();
        String text = required(args, "text");
        String launcher = args.containsKey("alldocGeometry.launcher") ? required(args, "launcher") : null;
        int task = number(args, "taskId"), display = number(args, "displayId");
        int width = positive(args, "viewportWidth"), height = positive(args, "viewportHeight");
        int bodyWidth = positive(args, "bodyWidth"), bodyHeight = positive(args, "bodyHeight");
        int direction = number(args, "layoutDirection");
        require(direction <= 1, "layoutDirection must be LTR=0 or RTL=1");
        float density = scale(args, "density"), fontScale = scale(args, "fontScale");
        AtomicReference<JSONObject> result = new AtomicReference<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        runner.runOnMainSync(new Runnable() {
            @Override public void run() {
                try {
                    Collection<Activity> resumed = ActivityLifecycleMonitorRegistry.getInstance()
                            .getActivitiesInStage(Stage.RESUMED);
                    require(resumed.size() == 1, "one already-resumed Activity required");
                    Activity activity = resumed.iterator().next();
                    require(activity instanceof NativeActivity
                            && ReaderGeometryTarget.matchesLauncher(launcher, activity.getClass().getName(),
                                    activity.getComponentName().getClassName())
                            && ReaderGeometryTarget.APP.equals(activity.getPackageName())
                            && ReaderGeometryTarget.APP.equals(activity.getComponentName().getPackageName())
                            && activity.getTaskId() == task, "original migration Activity/task required");
                    View decor = activity.getWindow().getDecorView();
                    require(decor.getDisplay() != null && decor.getDisplay().getDisplayId() == display,
                            "original display required");
                    require(decor.getWidth() == width && decor.getHeight() == height,
                            "viewport differs from the caller's bound configuration");
                    JSONObject sample = ReaderTextGeometry.capture(activity, text, "Document text");
                    JSONArray bounds = sample.getJSONArray("screen_bounds");
                    require(bounds.getInt(2) - bounds.getInt(0) == bodyWidth
                            && bounds.getInt(3) - bounds.getInt(1) == bodyHeight,
                            "body bounds differ from the bound configuration");
                    require(Float.compare((float) sample.getDouble("density"), density) == 0
                            && Float.compare((float) sample.getDouble("font_scale"), fontScale) == 0
                            && sample.getInt("layout_direction") == direction,
                            "text configuration differs from the bound configuration");
                    require(ActivityLifecycleMonitorRegistry.getInstance().getLifecycleStageOf(activity)
                            == Stage.RESUMED, "Activity retired during observation");
                    require(activity.getWindow().getDecorView() == decor && activity.getTaskId() == task
                            && decor.getDisplay() != null && decor.getDisplay().getDisplayId() == display
                            && decor.getWidth() == width && decor.getHeight() == height,
                            "window changed during observation");
                    sample.put("task_id", task).put("display_id", display)
                            .put("viewport_width", width).put("viewport_height", height)
                            .put("captured_elapsed_realtime_nanos", SystemClock.elapsedRealtimeNanos());
                    result.set(sample);
                } catch (Exception | AssertionError failure) { error.set(failure); }
            }
        });
        if (error.get() != null) throw new AssertionError("Reader geometry refused", error.get());
        require(result.get() != null, "no Reader geometry receipt");
        return result.get();
    }

    private static String required(Bundle args, String name) {
        String value = args.getString("alldocGeometry." + name);
        require(value != null && !value.isEmpty(), "missing bound geometry argument: " + name);
        return value;
    }
    private static int number(Bundle args, String name) {
        int value = Integer.parseInt(required(args, name));
        require(value >= 0, "negative geometry argument: " + name);
        return value;
    }
    private static int positive(Bundle args, String name) {
        int value = number(args, name);
        require(value > 0, "empty geometry argument: " + name);
        return value;
    }
    private static float scale(Bundle args, String name) {
        float value = Float.parseFloat(required(args, name));
        require(Float.isFinite(value) && value > 0, "invalid text scale: " + name);
        return value;
    }
    private static void require(boolean ok, String reason) {
        if (!ok) throw new IllegalStateException(reason);
    }
}
