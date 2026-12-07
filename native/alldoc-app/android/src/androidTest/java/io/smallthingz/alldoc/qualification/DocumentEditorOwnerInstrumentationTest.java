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
import app.smallthingz.alldoc.ui.DocumentEditWindow;
import app.smallthingz.alldoc.ui.DocumentEditorStore;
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
            Fragment original = activity.getFragmentManager().findFragmentByTag(TAG);
            assertTrue("the native binder must have installed the app owner", original instanceof DocumentEditorStore);
            assertSame(activity, original.getActivity());
            assertTrue(original.getRetainInstance());
            assertNull("state holder must not own a second editor view", original.getView());
            Object store = ((DocumentEditorStore) original).getViewModelStore();
            try {
                DocumentEditWindow.bindInCreate((NativeActivity) activity);
                fail("a resumed Activity cannot install a new in-create binding");
            } catch (IllegalStateException expected) { /* no retained owner or model replaced */ }
            assertSame(original, activity.getFragmentManager().findFragmentByTag(TAG));
            assertSame(store, ((DocumentEditorStore) original).getViewModelStore());
        });
    }

    @Test(timeout = 10000)
    public void resumedReceiverOwnsItsReadyPostRestorationWindow() throws Exception {
        onCurrent(activity -> {
            Fragment original = activity.getFragmentManager().findFragmentByTag(TAG);
            assertTrue(original instanceof DocumentEditorStore);
            // Observe the existing original binding only; never create a model or rebind.
            java.lang.reflect.Field field = DocumentEditorStore.class.getDeclaredField("window");
            field.setAccessible(true);
            Object reference = field.get(original);
            assertTrue(reference instanceof java.lang.ref.WeakReference);
            Object value = ((java.lang.ref.WeakReference<?>) reference).get();
            assertTrue(value instanceof DocumentEditWindow);
            DocumentEditWindow window = (DocumentEditWindow) value;
            assertTrue(window.isReady());
            assertNull(window.initializationFailure());
            assertSame(window, window.lifecycleFor(activity));
            assertSame(original, activity.getFragmentManager().findFragmentByTag(TAG));
        });
    }

    @Test(timeout = 10000)
    public void ordinaryNativeActivityCannotBorrowTheDocumentEditorOwner() throws Exception {
        onCurrent(activity -> {
            Fragment original = activity.getFragmentManager().findFragmentByTag(TAG);
            assertTrue(original instanceof DocumentEditorStore);
            try {
                // No onCreate, attach, native entry or view is invoked on this wrong receiver.
                DocumentEditWindow.bindInCreate(new NativeActivity());
                fail("ordinary NativeActivity must not pass the exact receiver check");
            } catch (IllegalArgumentException expected) { }
            assertSame(original, activity.getFragmentManager().findFragmentByTag(TAG));
        });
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
                } catch (Exception | AssertionError error) { failure.set(error); }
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
