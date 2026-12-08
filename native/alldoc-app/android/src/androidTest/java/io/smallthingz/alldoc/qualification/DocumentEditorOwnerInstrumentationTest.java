// SPDX-License-Identifier: Apache-2.0
package io.smallthingz.alldoc.qualification;

import android.app.Activity;
import android.app.Fragment;
import android.app.Instrumentation;
import android.app.NativeActivity;
import android.os.Bundle;
import android.view.View;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry;
import androidx.test.runner.lifecycle.Stage;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

/** Existing runner and an already-owned matching receiver only. These checks do not launch,
 * navigate, open documents, create a model, recreate an Activity or attest IME/leave behavior.
 */
@SuppressWarnings("deprecation")
@RunWith(AndroidJUnit4.class)
public final class DocumentEditorOwnerInstrumentationTest {
    private static final String TAG = "app.smallthingz.alldoc.document-editor-store";

    @Test(timeout = 10000)
    public void registeredStateOwnerHasNoSecondViewAndCannotRebindAfterStart() throws Exception {
        onCurrent(activity -> {
            Fragment original = owner(activity);
            assertSame(activity, original.getActivity());
            assertTrue(original.getRetainInstance());
            assertNull("state holder must not own a second editor view", original.getView());
            Method getStore = original.getClass().getMethod("getViewModelStore");
            Object store = getStore.invoke(original);
            assertNotNull(store);
            assertBindRejected(activity, (NativeActivity) activity, IllegalStateException.class);
            assertSame(original, activity.getFragmentManager().findFragmentByTag(TAG));
            assertSame(store, getStore.invoke(original));
        });
    }

    @Test(timeout = 10000)
    public void resumedReceiverOwnsItsReadyPostRestorationWindow() throws Exception {
        onCurrent(activity -> {
            Fragment original = owner(activity);
            // Observe the existing original binding only; never create a model or rebind.
            java.lang.reflect.Field field = original.getClass().getDeclaredField("window");
            field.setAccessible(true);
            Object reference = field.get(original);
            assertTrue(reference instanceof java.lang.ref.WeakReference);
            Object value = ((java.lang.ref.WeakReference<?>) reference).get();
            Class<?> window = editorType(activity, "DocumentEditWindow");
            assertTrue(window.isInstance(value));
            assertEquals(Boolean.TRUE, window.getMethod("isReady").invoke(value));
            assertNull(window.getMethod("initializationFailure").invoke(value));
            assertSame(value, window.getMethod("lifecycleFor", Activity.class).invoke(value, activity));
            assertSame(original, activity.getFragmentManager().findFragmentByTag(TAG));
        });
    }

    @Test(timeout = 10000)
    public void ordinaryNativeActivityCannotBorrowTheDocumentEditorOwner() throws Exception {
        onCurrent(activity -> {
            Fragment original = owner(activity);
            // No attach, onCreate or native entry is invoked on the wrong receiver.
            assertBindRejected(activity, new NativeActivity(), IllegalArgumentException.class);
            assertSame(original, activity.getFragmentManager().findFragmentByTag(TAG));
        });
    }

    // The stock migration profile has no editor classes. Test the actual target's
    // kept ABI *after* receiver selection; absence is a failure, never a skip.
    private static Class<?> editorType(Activity target, String name) throws ClassNotFoundException {
        return Class.forName("app.smallthingz.alldoc.ui." + name, false, target.getClassLoader());
    }

    private static Fragment owner(Activity activity) throws ClassNotFoundException {
        Fragment original = activity.getFragmentManager().findFragmentByTag(TAG);
        assertTrue("the native binder must have installed the app owner",
                editorType(activity, "DocumentEditorStore").isInstance(original));
        return original;
    }

    private static void assertBindRejected(Activity target, NativeActivity receiver,
            Class<? extends RuntimeException> expected) throws ReflectiveOperationException {
        Method bind = editorType(target, "DocumentEditWindow").getMethod("bindInCreate", NativeActivity.class);
        try {
            bind.invoke(null, receiver);
            fail("bindInCreate accepted an ineligible receiver");
        } catch (InvocationTargetException failure) {
            if (!expected.isInstance(failure.getCause())) throw failure;
        }
    }

    private interface Check { void run(Activity activity) throws Exception; }

    private static void onCurrent(Check check) throws Exception {
        Instrumentation runner = InstrumentationRegistry.getInstrumentation();
        ReaderGeometryTarget.read(runner.getTargetContext().getPackageName(),
                runner.getContext().getPackageName(), () -> {
            Bundle args = InstrumentationRegistry.getArguments();
            int task = boundNumber(args, "taskId"), display = boundNumber(args, "displayId");
            AtomicReference<Throwable> failure = new AtomicReference<>();
            runner.runOnMainSync(() -> {
                try {
                    Collection<Activity> resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED);
                    assertEquals("one already-resumed owned Activity required", 1, resumed.size());
                    Activity activity = resumed.iterator().next();
                    assertEquals("io.smallthingz.nativeui.DocumentActivity", activity.getClass().getName());
                    assertEquals(ReaderGeometryTarget.APP, activity.getPackageName());
                    assertEquals(ReaderGeometryTarget.APP, activity.getComponentName().getPackageName());
                    assertEquals(task, activity.getTaskId());
                    View decor = activity.getWindow().getDecorView();
                    assertNotNull(decor.getDisplay());
                    assertEquals(display, decor.getDisplay().getDisplayId());
                    check.run(activity);
                    assertSame(decor, activity.getWindow().getDecorView());
                    assertEquals(task, activity.getTaskId());
                    assertEquals(Stage.RESUMED, ActivityLifecycleMonitorRegistry.getInstance().getLifecycleStageOf(activity));
                } catch (Exception | AssertionError | LinkageError error) { failure.set(error); }
            });
            if (failure.get() != null) throw new AssertionError("Document editor owner check failed", failure.get());
            return new JSONObject().put("scope", "owner/binding only; not editor or lifecycle execution parity");
        });
    }

    private static int boundNumber(Bundle args, String name) {
        String value = args.getString("alldocEditor." + name);
        if (value == null) throw new IllegalArgumentException("missing bound editor argument: " + name);
        int result = Integer.parseInt(value);
        if (result < 0) throw new IllegalArgumentException("negative bound editor argument: " + name);
        return result;
    }
}
