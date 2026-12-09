// SPDX-License-Identifier: Apache-2.0
package io.smallthingz.alldoc.qualification;

import android.graphics.Rect;
import android.os.Bundle;
import android.text.Layout;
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

/** Observe the already arranged Library fixture on its original managed window. */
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

    /** Compare the arranged keyboard endpoint to the stock Library D-pad case. Never take focus. */
    @Test public void keyboardFocusedDocumentShowsTheWholeCaption() throws Exception {
        Bundle args = InstrumentationRegistry.getArguments();
        Assume.assumeTrue("requires a fixture row already focused by keyboard",
                "true".equals(args.getString("alldocLibrary.focusedCaption")));
        String caption = args.getString("alldocLibrary.fixtureLabel");
        String name = args.getString("alldocLibrary.fixtureAccessibleName");
        assertFalse("fixture caption required", TextUtils.isEmpty(caption));
        assertFalse("fixture accessible name required", TextUtils.isEmpty(name));
        Bundle sample = new Bundle();
        DocumentEditorOwnerInstrumentationTest.onCurrent(activity -> {
            View root = activity.findViewById(android.R.id.content);
            assertTrue("fixture window must own focus", root.hasWindowFocus());
            // Match the focused view, never another copy of a same-title document.
            View focus = root.findFocus();
            assertSame(activity.getCurrentFocus(), focus);
            assertTrue("the focused control is not a document button", focus instanceof Button);
            Button row = (Button) focus;
            assertEquals(caption, row.getText().toString());
            assertTrue(TextUtils.equals(name, row.getContentDescription()));
            for (View v = row; v != null; v = v.getParent() instanceof View ? (View) v.getParent() : null)
                assertFalse("fixture layout pending", v.isLayoutRequested());
            Layout layout = row.getLayout();
            assertNotNull(layout);
            // Compare the rendered text, not just the backing string (e.g. all-caps transformation).
            assertTrue("displayed caption differs from the filename", TextUtils.equals(caption, layout.getText()));
            int lines = layout.getLineCount();
            assertTrue(lines > 0);
            assertEquals("truncated caption", caption.length(), layout.getLineVisibleEnd(lines - 1));
            Rect clip = new Rect();
            assertTrue(row.getLocalVisibleRect(clip));
            Rect visibleRow = new Rect(clip);
            // Both rectangles use the widget's scrolled local coordinates.
            assertTrue(clip.intersect(row.getScrollX() + row.getCompoundPaddingLeft(),
                    row.getScrollY() + row.getCompoundPaddingTop(),
                    row.getScrollX() + row.getWidth() - row.getCompoundPaddingRight(),
                    row.getScrollY() + row.getHeight() - row.getCompoundPaddingBottom()));
            int x = row.getCompoundPaddingLeft();
            int y = row.getBaseline() - layout.getLineBaseline(0);
            int[] window = new int[2];
            row.getLocationInWindow(window);
            Rect captionBox = new Rect();
            for (int i = 0; i < lines; i++) {
                assertEquals("ellipsized caption", 0, layout.getEllipsisCount(i));
                Rect line = new Rect(x + (int) Math.floor(layout.getLineLeft(i)), y + layout.getLineTop(i),
                        x + (int) Math.ceil(layout.getLineRight(i)), y + layout.getLineBottom(i));
                assertTrue("caption line outside visible text area: " + line + " / " + clip, clip.contains(line));
                captionBox.union(line);
            }
            captionBox.offset(window[0] - row.getScrollX(), window[1] - row.getScrollY());
            visibleRow.offset(window[0] - row.getScrollX(), window[1] - row.getScrollY());
            sample.putParcelable("alldoc.library.rowVisibleInWindow", visibleRow);
            sample.putParcelable("alldoc.library.rowInWindow", new Rect(window[0], window[1],
                    window[0] + row.getWidth(), window[1] + row.getHeight()));
            root.getLocationInWindow(window);
            sample.putIntArray("alldoc.library.contentOriginInWindow", window);
            sample.putInt("alldoc.library.layoutDirection", root.getLayoutDirection());
            AccessibilityNodeInfo node = row.createAccessibilityNodeInfo();
            try {
                assertTrue(node.isFocused() && node.isVisibleToUser() && node.isClickable() && node.isEnabled());
                assertTrue(TextUtils.equals(name, node.getContentDescription()));
                // Accessibility focus is independent of keyboard focus; neither proves spoken output.
                sample.putBoolean("alldoc.library.accessibilityFocused", node.isAccessibilityFocused());
            } finally { node.recycle(); }
            sample.putParcelable("alldoc.library.captionLinesInWindow", captionBox);
            sample.putInt("alldoc.library.captionLineCount", lines);
            sample.putInt("alldoc.library.displayId", row.getDisplay().getDisplayId());
            sample.putInt("alldoc.library.densityDpi", row.getResources().getDisplayMetrics().densityDpi);
            sample.putFloat("alldoc.library.fontScale", row.getResources().getConfiguration().fontScale);
            sample.putIntArray("alldoc.library.contentSizePx", new int[] {root.getWidth(), root.getHeight()});
        });
        InstrumentationRegistry.getInstrumentation().sendStatus(0, sample);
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
