// SPDX-License-Identifier: Apache-2.0
package io.smallthingz.alldoc.qualification;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.PixelCopy;
import android.view.ViewTreeObserver;
import android.os.Bundle;
import android.text.Layout;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.TextView;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.security.MessageDigest;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

/** Observe the already arranged Library fixture on its original managed window. */
@RunWith(AndroidJUnit4.class)
public final class LibraryPagingInstrumentationTest {
    /** Observe the four already-arranged filter choices; never change filters or focus. */
    @Test public void filterChoicesExposeStockNamesAndCheckedStates() throws Exception {
        String value = InstrumentationRegistry.getArguments().getString("alldocLibrary.filterHiddenMask");
        Assume.assumeTrue("requires the open filter menu and its known mask", value != null);
        int mask = Integer.parseInt(value);
        assertTrue("expected a four-category mask", mask >= 0 && mask <= 15);
        DocumentEditorOwnerInstrumentationTest.onCurrent(activity -> {
            View root = activity.findViewById(android.R.id.content);
            String[] labels = {"Documents", "Presentations", "Spreadsheets", "Books"};
            for (int i = 0; i < labels.length; i++) {
                String label = labels[i], name = "Library: " + label;
                CheckBox box = unique(root, CheckBox.class, v -> TextUtils.equals(name, v.getContentDescription()));
                assertNotNull("missing visible " + name, box);
                boolean included = (mask & (1 << i)) == 0;
                assertEquals(label, box.getText().toString());
                assertEquals(included, box.isChecked());
                AccessibilityNodeInfo node = box.createAccessibilityNodeInfo();
                try {
                    assertTrue(TextUtils.equals(name, node.getContentDescription()));
                    assertTrue(node.isVisibleToUser() && node.isEnabled() && node.isFocusable());
                    assertTrue(node.isCheckable() && node.isClickable());
                    assertEquals(included, node.isChecked());
                    assertTrue(node.getActionList().contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK));
                } finally {
                    node.recycle();
                }
            }
        });
    }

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
            View row = documentRow(root, rowLabel, null);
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
            View row = documentRow(root, caption, name);
            assertNotNull("expected this document and format in the current Library", row);
            assertTrue(row.getGlobalVisibleRect(new Rect()));
            AccessibilityNodeInfo node = row.createAccessibilityNodeInfo();
            try {
                // A grouped stock row labels its actionable parent; its filename is a child.
                if (row instanceof Button || node.getText() != null)
                    assertTrue(TextUtils.equals(caption, node.getText()));
                assertTrue(TextUtils.equals(name, node.getContentDescription()));
                assertTrue(node.isVisibleToUser() && node.isEnabled() && node.isClickable() && node.isFocusable());
                assertTrue(node.getActionList().contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK));
            } finally {
                node.recycle();
            }
        });
    }

    /** Sample an already arranged first/second compact column pair. Never scroll, focus or open. */
    @Test public void compactColumnPairUsesBothStockEdges() throws Exception {
        Bundle args = InstrumentationRegistry.getArguments();
        String direction = args.getString("alldocLibrary.compactPairDirection");
        Assume.assumeTrue("requires an arranged odd-width compact pair", direction != null);
        assertTrue("expected ltr or rtl", "ltr".equals(direction) || "rtl".equals(direction));
        String first = args.getString("alldocLibrary.firstColumnName");
        String second = args.getString("alldocLibrary.secondColumnName");
        assertTrue("two distinct fixture names required",
                !TextUtils.isEmpty(first) && !TextUtils.isEmpty(second) && !first.equals(second));
        boolean rtl = "rtl".equals(direction);
        Bundle sample = new Bundle();
        DocumentEditorOwnerInstrumentationTest.onCurrent(activity -> {
            View root = activity.findViewById(android.R.id.content);
            assertTrue(root.isAttachedToWindow() && root.hasWindowFocus());
            assertEquals(rtl ? View.LAYOUT_DIRECTION_RTL : View.LAYOUT_DIRECTION_LTR, root.getLayoutDirection());
            int width = root.getWidth();
            assertEquals("fixture must exercise a spare physical pixel", 1, width % 2);
            View a = unique(root, View.class, v -> TextUtils.equals(first, v.getContentDescription()) && documentTitle(v) != null);
            View b = unique(root, View.class, v -> TextUtils.equals(second, v.getContentDescription()) && documentTitle(v) != null);
            assertNotNull("first document not mounted", a);
            assertNotNull("second document not mounted", b);
            Rect left = rowRelativeToHome(root, rtl ? b : a);
            Rect right = rowRelativeToHome(root, rtl ? a : b);
            float density = root.getResources().getDisplayMetrics().density;
            int decoration = Math.round(6 * density);
            int side = Math.round(10 * density) + decoration;
            assertTrue("expected two visible columns in one row", left.width() > 0 && left.height() > 0
                    && left.top == right.top && left.bottom == right.bottom && left.right < right.left);
            assertEquals(side, left.left);
            assertEquals(side, width - right.right);
            assertEquals(2 * decoration, right.left - left.right);
            assertEquals("GridLayoutManager gives the right column the remainder in either direction",
                    left.width() + 1, right.width());
            sample.putParcelable("alldoc.library.leftColumn", left);
            sample.putParcelable("alldoc.library.rightColumn", right);
            sample.putInt("alldoc.library.widthPx", width);
            sample.putInt("alldoc.library.densityDpi", root.getResources().getDisplayMetrics().densityDpi);
            sample.putString("alldoc.library.direction", direction);
        });
        InstrumentationRegistry.getInstrumentation().sendStatus(0, sample);
    }

    private static Rect rowRelativeToHome(View root, View row) {
        assertSame(root.getWindowToken(), row.getWindowToken());
        for (View v = row; ; v = (View) v.getParent()) {
            assertFalse("row layout pending", v.isLayoutRequested());
            if (v == root) break;
            assertTrue("row no longer beneath Home", v.getParent() instanceof View);
        }
        Rect visible = new Rect();
        assertTrue(row.getLocalVisibleRect(visible));
        assertEquals("row clipped on left", row.getScrollX(), visible.left);
        assertEquals("row clipped on right", row.getScrollX() + row.getWidth(), visible.right);
        int[] home = new int[2], point = new int[2];
        root.getLocationInWindow(home);
        row.getLocationInWindow(point);
        int x = point[0] - home[0], y = point[1] - home[1];
        return new Rect(x, y, x + row.getWidth(), y + row.getHeight());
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
            View row = root.findFocus();
            assertNotNull("no keyboard focus in the fixture", row);
            assertSame(activity.getCurrentFocus(), row);
            TextView title = documentTitle(row);
            assertNotNull("the focused row does not own a visible document title", title);
            assertEquals(caption, title.getText().toString());
            assertTrue(TextUtils.equals(name, row.getContentDescription()));
            for (View v = title; v != null; v = v.getParent() instanceof View ? (View) v.getParent() : null)
                assertFalse("fixture layout pending", v.isLayoutRequested());
            Layout layout = title.getLayout();
            assertNotNull(layout);
            // Compare the rendered text, not just the backing string (e.g. all-caps transformation).
            assertTrue("displayed caption differs from the filename", TextUtils.equals(caption, layout.getText()));
            int lines = layout.getLineCount();
            assertTrue(lines > 0);
            assertEquals("truncated caption", caption.length(), layout.getLineVisibleEnd(lines - 1));
            Rect clip = new Rect();
            assertTrue(title.getLocalVisibleRect(clip));
            // Both rectangles use the title's scrolled local coordinates.
            assertTrue(clip.intersect(title.getScrollX() + title.getCompoundPaddingLeft(),
                    title.getScrollY() + title.getCompoundPaddingTop(),
                    title.getScrollX() + title.getWidth() - title.getCompoundPaddingRight(),
                    title.getScrollY() + title.getHeight() - title.getCompoundPaddingBottom()));
            int x = title.getCompoundPaddingLeft();
            int y = title.getBaseline() - layout.getLineBaseline(0);
            int[] window = new int[2];
            title.getLocationInWindow(window);
            Rect captionBox = new Rect();
            for (int i = 0; i < lines; i++) {
                assertEquals("ellipsized caption", 0, layout.getEllipsisCount(i));
                Rect line = new Rect(x + (int) Math.floor(layout.getLineLeft(i)), y + layout.getLineTop(i),
                        x + (int) Math.ceil(layout.getLineRight(i)), y + layout.getLineBottom(i));
                assertTrue("caption line outside visible text area: " + line + " / " + clip, clip.contains(line));
                captionBox.union(line);
            }
            captionBox.offset(window[0] - title.getScrollX(), window[1] - title.getScrollY());
            Rect visibleRow = new Rect();
            assertTrue(row.getLocalVisibleRect(visibleRow));
            row.getLocationInWindow(window);
            visibleRow.offset(window[0] - row.getScrollX(), window[1] - row.getScrollY());
            sample.putParcelable("alldoc.library.rowVisibleInWindow", visibleRow);
            sample.putParcelable("alldoc.library.rowInWindow", new Rect(window[0], window[1],
                    window[0] + row.getWidth(), window[1] + row.getHeight()));
            root.getLocationInWindow(window);
            sample.putIntArray("alldoc.library.contentOriginInWindow", window);
            sample.putInt("alldoc.library.layoutDirection", root.getLayoutDirection());
            AccessibilityNodeInfo node = row.createAccessibilityNodeInfo();
            try {
                assertTrue(node.isFocused() && node.isFocusable() && node.isVisibleToUser()
                        && node.isClickable() && node.isEnabled());
                assertTrue(node.getActionList().contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK));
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

    // RGBA8, row-major, stock HOME-DPAD-LANDSCAPE-01 final-caption-before-assert.png
    // (SHA-256 8807f95ff6399a9da5ddd24ef48e40cdb3ff29abb5de49aea2861e299a54a94d).
    // Only the visible fixture row, not the entire window or other Library titles.
    private static final String STOCK_ROW_RGBA = "dd910f753e23afbedde4ba686f1a0e452c67215db71e9b5c974d14297d14acf9";

    /** Stock NativeReaderHomeTest.assertTabs on an already visible, enabled dock.
     * Reads the accessibility nodes without performing an action or moving focus.
     * This tests the platform contract, not the speech produced by TalkBack.
     */
    @Test public void homeTabsExposeSelectionSeparatelyFromTheirNames() throws Exception {
        String expected = InstrumentationRegistry.getArguments().getString("alldocHome.selectedTab");
        Assume.assumeNotNull(expected);
        assertTrue("expected a visible Home destination",
                "Recents".equals(expected) || "Library".equals(expected) || "Folders".equals(expected));
        DocumentEditorOwnerInstrumentationTest.onCurrent(activity -> {
            View root = activity.findViewById(android.R.id.content);
            assertTrue(root.isAttachedToWindow() && root.hasWindowFocus());
            View focus = activity.getCurrentFocus();
            float minimum = 48f * root.getResources().getDisplayMetrics().density;
            for (String label : new String[]{"Recents", "Library", "Folders"}) {
                boolean selected = label.equals(expected);
                View tab = unique(root, View.class, view -> {
                    if (!view.isClickable()) return false;
                    CharSequence name = view.getContentDescription();
                    if (TextUtils.isEmpty(name) && view instanceof TextView) name = ((TextView) view).getText();
                    // Locate legacy controls too, so a caption suffix can't pass as a state.
                    return TextUtils.equals(label, name) || TextUtils.equals(label + " (selected)", name);
                });
                assertNotNull("missing Home tab: " + label, tab);
                assertTrue(label + " must be reachable", tab.isEnabled() && tab.isFocusable()
                        && tab.getGlobalVisibleRect(new Rect()));
                assertTrue(label + " touch target", tab.getWidth() + 1f >= minimum && tab.getHeight() + 1f >= minimum);
                assertEquals(label + " view selection", selected, tab.isSelected());
                AccessibilityNodeInfo node = tab.createAccessibilityNodeInfo();
                try {
                    assertEquals(label, String.valueOf(node.getContentDescription()));
                    assertEquals("android.app.ActionBar$Tab", String.valueOf(node.getClassName()));
                    assertFalse("a tab is not a checkbox", node.isCheckable());
                    assertEquals(label + " accessible selection", selected, node.isSelected());
                    assertTrue(node.isEnabled() && node.isClickable() && node.isFocusable() && node.isVisibleToUser());
                    assertTrue(node.getActionList().contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK));
                    if (Build.VERSION.SDK_INT >= 30)
                        assertEquals(selected ? "Selected" : "Not selected", String.valueOf(node.getStateDescription()));
                } finally {
                    node.recycle();
                }
            }
            assertSame("reading tab semantics must not move keyboard focus", focus, activity.getCurrentFocus());
        });
    }

    private static boolean selectedLibraryTab(View view) {
        return homeTab(view, "Library", true);
    }

    static boolean homeTab(View view, String title, boolean selected) {
        if (!view.isShown() || !view.isEnabled() || !view.isClickable() || !view.isFocusable()) return false;
        CharSequence label = view.getContentDescription();
        if (TextUtils.isEmpty(label) && view instanceof TextView) label = ((TextView) view).getText();
        if (TextUtils.equals(title + " (selected)", label)) return selected;
        return TextUtils.equals(title, label) && selected == (view.isSelected()
                || (Build.VERSION.SDK_INT >= 30 && TextUtils.equals("Selected", view.getStateDescription())));
    }

    private static Rect fixtureBounds(Activity activity, View row, View selectedTab) {
        View root = activity.findViewById(android.R.id.content);
        assertTrue(root.hasWindowFocus() && root.isHardwareAccelerated());
        assertSame(row, root.findFocus());
        assertSame(row, activity.getCurrentFocus());
        assertTrue(row.isShown() && row.isAttachedToWindow() && row.isEnabled() && row.isClickable());
        assertTrue(TextUtils.equals("Report 18.pptx, Presentation", row.getContentDescription()));
        assertEquals(View.LAYOUT_DIRECTION_LTR, root.getLayoutDirection());
        assertEquals(421, root.getResources().getDisplayMetrics().densityDpi);
        assertEquals(2f, root.getResources().getConfiguration().fontScale, 0f);
        assertEquals(947, root.getWidth());
        assertEquals(632, root.getHeight());
        for (View v = row; v != null; v = v.getParent() instanceof View ? (View) v.getParent() : null)
            assertFalse("layout pending during stock comparison", v.isLayoutRequested());
        int[] xy = new int[2], origin = new int[2];
        row.getLocationInWindow(xy);
        root.getLocationInWindow(origin);
        if (selectedTab != null) {
            assertTrue(selectedLibraryTab(selectedTab));
            Rect cell = rowRelativeToHome(root, selectedTab);
            // The stock weighted collection ends at y=415. Navigation follows its
            // 4dp gap and leaves an 8dp bottom margin at this fixture's 421dpi.
            assertEquals("full Library tab hit bounds relative to Home",
                    new Rect(332, 426, 616, 611), cell);
            Rect visible = new Rect();
            assertTrue(selectedTab.getLocalVisibleRect(visible));
            visible.offset(cell.left - selectedTab.getScrollX(), cell.top - selectedTab.getScrollY());
            Rect crop = new Rect(332, 450, 616, 610);
            assertTrue("stock icon, label and indicator area must be inside the visible tab", visible.contains(crop));
            crop.offset(origin[0], origin[1]);
            return crop;
        }
        int x = xy[0] - origin[0], y = xy[1] - origin[1];
        assertEquals("full row relative to Home", new Rect(42, 216, 905, 469),
                new Rect(x, y, x + row.getWidth(), y + row.getHeight()));
        Rect visible = new Rect();
        assertTrue(row.getLocalVisibleRect(visible));
        visible.offset(x - row.getScrollX(), y - row.getScrollY());
        assertEquals("clipped row relative to Home", new Rect(42, 216, 905, 415), visible);
        visible.offset(origin[0], origin[1]);
        return visible;
    }

    /** Compare the prearranged light-palette stock fixture; do not open, scroll, or acquire focus. */
    @Test public void focusedReportMatchesStockRowPixels() throws Exception {
        Assume.assumeTrue("requires the owned, light, 18-report landscape fixture at its final focus",
                "report18-light".equals(InstrumentationRegistry.getArguments().getString("alldocLibrary.stockRowPixels")));
        compareFocusedFixturePixels(false);
    }

    @Test public void selectedLibraryTabMatchesStockIconLabelAndIndicatorPixels() throws Exception {
        Assume.assumeTrue("requires the owned, light, focused report fixture",
                "report18-light".equals(InstrumentationRegistry.getArguments().getString("alldocLibrary.stockTabPixels")));
        compareFocusedFixturePixels(true);
    }

    private static void compareFocusedFixturePixels(boolean tabPixels) throws Exception {
        Assume.assumeTrue(Build.VERSION.SDK_INT >= 29);
        CompletableFuture<Void> committed = new CompletableFuture<>();
        CompletableFuture<Bitmap> copy = new CompletableFuture<>();
        Runnable frame = () -> committed.complete(null);
        ViewTreeObserver[] observer = new ViewTreeObserver[1];
        View[] focus = new View[1], tab = new View[1];
        Rect[] region = new Rect[1];
        Object[] token = new Object[1];
        try {
            DocumentEditorOwnerInstrumentationTest.onCurrent(activity -> {
                focus[0] = activity.getCurrentFocus();
                assertNotNull("an already-focused fixture row is required", focus[0]);
                if (tabPixels) {
                    View root = activity.findViewById(android.R.id.content);
                    tab[0] = unique(root, View.class, LibraryPagingInstrumentationTest::selectedLibraryTab);
                    assertNotNull("selected Library tab not mounted", tab[0]);
                }
                region[0] = fixtureBounds(activity, focus[0], tab[0]);
                token[0] = focus[0].getWindowToken();
                assertNotNull(token[0]);
                View decor = activity.getWindow().getDecorView();
                observer[0] = decor.getViewTreeObserver();
                observer[0].registerFrameCommitCallback(frame);
                decor.postInvalidateOnAnimation();
            });
            committed.get(5, TimeUnit.SECONDS);
            DocumentEditorOwnerInstrumentationTest.onCurrent(activity -> {
                assertSame(token[0], focus[0].getWindowToken());
                assertEquals(region[0], fixtureBounds(activity, focus[0], tab[0]));
                Bitmap pixels = Bitmap.createBitmap(region[0].width(), region[0].height(), Bitmap.Config.ARGB_8888);
                try {
                    PixelCopy.request(activity.getWindow(), new Rect(region[0]), pixels, status -> {
                        if (status == PixelCopy.SUCCESS && copy.complete(pixels)) return;
                        pixels.recycle();
                        if (status != PixelCopy.SUCCESS)
                            copy.completeExceptionally(new AssertionError("fixture PixelCopy status " + status));
                    }, new Handler(Looper.getMainLooper()));
                } catch (RuntimeException failure) { pixels.recycle(); throw failure; }
            });
            Bitmap pixels = copy.get(5, TimeUnit.SECONDS);
            DocumentEditorOwnerInstrumentationTest.onCurrent(activity -> {
                assertSame(token[0], focus[0].getWindowToken());
                assertEquals(region[0], fixtureBounds(activity, focus[0], tab[0]));
            });
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            int[] argb = new int[pixels.getWidth()];
            byte[] rgba = new byte[argb.length * 4];
            for (int y = 0; y < pixels.getHeight(); y++) {
                pixels.getPixels(argb, 0, argb.length, 0, y, argb.length, 1);
                hashRow(hash, argb, rgba);
            }
            assertEquals(tabPixels ? "selected Library tab RGBA differs from stock" : "visible focused Library row RGBA differs from stock",
                    tabPixels ? "f018c17d588181012af6e9e480823f9dcdfb591d630ebeec660ae9d0addf461d" : STOCK_ROW_RGBA,
                    String.format(java.util.Locale.ROOT, "%064x", new java.math.BigInteger(1, hash.digest())));
        } finally {
            copy.whenComplete((image, error) -> { if (image != null) image.recycle(); });
            copy.cancel(false);
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                if (observer[0] != null && observer[0].isAlive()) observer[0].unregisterFrameCommitCallback(frame);
            });
        }
    }

    static void hashRow(MessageDigest hash, int[] argb, byte[] rgba) {
        int i = 0;
        for (int pixel : argb) {
            rgba[i++] = (byte) (pixel >>> 16);
            rgba[i++] = (byte) (pixel >>> 8);
            rgba[i++] = (byte) pixel;
            rgba[i++] = (byte) (pixel >>> 24);
        }
        hash.update(rgba, 0, i);
    }

    private static TextView documentTitle(View row) {
        if (!row.isShown() || !row.isEnabled() || !row.isClickable() || !row.isFocusable()) return null;
        if (row instanceof Button) return (Button) row;
        if (!(row instanceof ViewGroup) || ((ViewGroup) row).getDescendantFocusability() != ViewGroup.FOCUS_BLOCK_DESCENDANTS)
            return null;
        return unique(row, TextView.class, text -> {
            if (!"document-title".equals(text.getTag())) return false;
            // Do not borrow a matching title from a nested actionable row.
            for (View v = text; v != row; v = (View) v.getParent())
                if (v.isClickable() || v.isFocusable()) return false;
            return true;
        });
    }

    private static View documentRow(View root, String caption, String name) {
        return unique(root, View.class, view -> {
            if (name != null && !TextUtils.equals(name, view.getContentDescription())) return false;
            TextView title = documentTitle(view);
            return title != null && TextUtils.equals(caption, title.getText());
        });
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
