// SPDX-License-Identifier: Apache-2.0
package io.smallthingz.alldoc.qualification;

import android.graphics.Rect;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.TextView;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.util.function.Predicate;
import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

/** Observe a previously arranged fixture failure on the original managed window. */
@RunWith(AndroidJUnit4.class)
public final class LibraryPagingInstrumentationTest {
    @Test public void retainedDocumentAndRetryExposeTheStockOrderAndAction() throws Exception {
        Bundle args = InstrumentationRegistry.getArguments();
        Assume.assumeTrue("requires a previously arranged fixture paging failure",
                args.containsKey("alldocLibrary.edge") || (args.containsKey("alldocLibrary.fixtureLabel")
                        && !args.containsKey("alldocLibrary.fixtureAccessibleName")));
        String edge = args.getString("alldocLibrary.edge");
        Assume.assumeFalse("initial failure uses the live-region check", "initial".equals(edge));
        assertTrue("expected earlier or later edge", "earlier".equals(edge) || "later".equals(edge));
        String rowLabel = args.getString("alldocLibrary.fixtureLabel");
        assertTrue("visible fixture row required", rowLabel != null && !rowLabel.isEmpty());
        boolean earlier = "earlier".equals(edge);
        String name = earlier ? "Retry earlier documents" : "Retry loading more documents";
        DocumentEditorOwnerInstrumentationTest.onCurrent(activity -> {
            View root = activity.findViewById(android.R.id.content);
            Button retry = uniqueButton(root, b -> TextUtils.equals(name, b.getContentDescription()));
            Button row = uniqueButton(root, b -> rowLabel.contentEquals(b.getText()));
            assertNotNull("retry action must be visible", retry);
            assertNotNull("fixture row must still be visible", row);
            assertNotSame(row, retry);
            assertTrue(row.isEnabled() && row.isClickable());
            assertEquals("Retry", retry.getText().toString());
            Rect file = new Rect(), control = new Rect();
            assertTrue(row.getGlobalVisibleRect(file));
            assertTrue(retry.getGlobalVisibleRect(control));
            assertTrue(earlier ? control.bottom <= file.top : file.bottom <= control.top);
            AccessibilityNodeInfo node = retry.createAccessibilityNodeInfo();
            try {
                assertEquals(name, String.valueOf(node.getContentDescription()));
                assertTrue(node.isEnabled() && node.isClickable() && node.isFocusable() && node.isVisibleToUser());
                assertTrue(node.getActionList().contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK));
            } finally {
                node.recycle();
            }
        });
    }

    @Test public void documentButtonSeparatesItsCaptionAndSpokenFormat() throws Exception {
        Bundle args = InstrumentationRegistry.getArguments();
        Assume.assumeTrue("requires a previously arranged document fixture",
                args.containsKey("alldocLibrary.fixtureAccessibleName"));
        String name = args.getString("alldocLibrary.fixtureAccessibleName");
        String caption = args.getString("alldocLibrary.fixtureLabel");
        assertTrue("explicit fixture caption and accessible name required",
                !TextUtils.isEmpty(caption) && !TextUtils.isEmpty(name) && !TextUtils.equals(caption, name));
        DocumentEditorOwnerInstrumentationTest.onCurrent(activity -> {
            View root = activity.findViewById(android.R.id.content);
            Button row = uniqueButton(root, b -> caption.contentEquals(b.getText())
                    && TextUtils.equals(name, b.getContentDescription()));
            assertNotNull("expected this document and format in the current Library", row);
            assertTrue(row.getGlobalVisibleRect(new Rect()));
            AccessibilityNodeInfo node = row.createAccessibilityNodeInfo();
            try {
                assertTrue(TextUtils.equals(caption, node.getText()));
                assertTrue(TextUtils.equals(name, node.getContentDescription()));
                assertTrue(node.isVisibleToUser() && node.isEnabled() && node.isClickable() && node.isFocusable());
                assertTrue(node.getActionList().contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK));
            } finally {
                node.recycle();
            }
        });
    }

    @Test public void initialLibraryFailureExposesOnePoliteStatusAndASeparateRetry() throws Exception {
        Bundle args = InstrumentationRegistry.getArguments();
        Assume.assumeTrue("requires an already arranged initial Library read failure",
                "initial".equals(args.getString("alldocLibrary.edge")));
        Bundle sample = new Bundle();
        DocumentEditorOwnerInstrumentationTest.onCurrent(activity -> {
            View root = activity.findViewById(android.R.id.content);
            String message = "Library results couldn't be updated.";
            TextView status = unique(root, TextView.class, t -> message.contentEquals(t.getText()));
            assertNotNull("initial read failure must be visible", status);
            Button retry = uniqueButton(root, b -> TextUtils.equals("Retry library results", b.getContentDescription()));
            assertNotNull("a distinct retry action must be visible", retry);
            assertNotSame(status, retry);
            assertEquals("Retry", retry.getText().toString());
            assertEquals(View.ACCESSIBILITY_LIVE_REGION_NONE, retry.getAccessibilityLiveRegion());
            assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, status.getAccessibilityLiveRegion());
            AccessibilityNodeInfo node = status.createAccessibilityNodeInfo();
            try {
                assertTrue(node.isVisibleToUser());
                assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, node.getLiveRegion());
                assertTrue(TextUtils.equals(message, node.getText()));
                assertFalse(node.isClickable());
                assertFalse(node.isFocusable());
            } finally {
                node.recycle();
            }
            if (LibraryFailureBounds.requested(args)) {
                sample.putAll(LibraryFailureBounds.read(root, status, retry));
            }
        });
        if (!sample.isEmpty()) InstrumentationRegistry.getInstrumentation().sendStatus(0, sample);
    }

    private static Button uniqueButton(View view, Predicate<Button> match) {
        return unique(view, Button.class, match);
    }

    private static <T extends View> T unique(View view, Class<T> type, Predicate<T> match) {
        if (view == null || !view.isShown()) return null;
        if (type.isInstance(view) && match.test(type.cast(view))) return type.cast(view);
        if (!(view instanceof ViewGroup)) return null;
        ViewGroup parent = (ViewGroup) view;
        T found = null;
        for (int i = 0; i < parent.getChildCount(); i++) {
            T child = unique(parent.getChildAt(i), type, match);
            if (child != null) {
                assertNull("ambiguous visible control", found);
                found = child;
            }
        }
        return found;
    }
}
