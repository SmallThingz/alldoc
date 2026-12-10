// SPDX-License-Identifier: Apache-2.0
package io.smallthingz.alldoc.qualification;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.os.SystemClock;
import android.text.Editable;
import android.view.KeyEvent;
import android.view.PixelCopy;
import android.view.MotionEvent;
import android.view.InputDevice;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.WindowInsets;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry;
import androidx.test.runner.lifecycle.Stage;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public final class LibrarySearchInstrumentationTest {
    /** Use only a prearranged read grant for tests/fixtures/report.docx. Do not create a grant or pick a file. */
    @Test public void incomingReportAndBackPreserveTheLastLibraryEdit() {
        Instrumentation runner = InstrumentationRegistry.getInstrumentation();
        String fixture = InstrumentationRegistry.getArguments().getString("alldocLibrary.incomingReportUri");
        org.junit.Assume.assumeTrue("requires the authorized nonprivate report fixture", fixture != null);
        android.net.Uri uri = android.net.Uri.parse(fixture);
        assertEquals("content", uri.getScheme());
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", tab -> assertTrue(tab.performClick()));
            activateIdleSearch(window);
            AtomicReference<EditText> old = new AtomicReference<>();
            whenVisible(window, EditText.class, e -> e.hasWindowFocus() && e.hasFocus()
                    && "Find documents".equals(e.getContentDescription()), e -> old.set(e));
            window.onActivity(activity -> {
                assertEquals(android.content.pm.PackageManager.PERMISSION_GRANTED, activity.checkUriPermission(uri,
                        android.os.Process.myPid(), android.os.Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION));
                EditText e = old.get();
                assertSame(e, activity.getCurrentFocus());
                assertEquals(0, e.length());
                InputConnection input = e.onCreateInputConnection(new EditorInfo());
                assertNotNull(input);
                assertTrue(input.commitText("field notes", 1));
                assertTrue(input.setSelection(9, 2));
                // Same UI dispatch: the result-wake socket cannot run between the edit and the offer.
                runner.callActivityOnNewIntent(activity, new Intent(Intent.ACTION_VIEW, uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
            });
            // The failure and loading screens can also have Back. Require the real report first.
            whenVisible(window, android.widget.TextView.class,
                    v -> "Field notes and measurements".contentEquals(v.getText()), title -> {
                assertFalse(old.get().isAttachedToWindow());
                Button back = find(title.getRootView(), Button.class, b -> "Back to Home".contentEquals(b.getText()));
                assertNotNull(back);
                assertTrue(back.performClick());
            });
            whenVisible(window, EditText.class, e -> e != old.get() && e.hasWindowFocus() && e.isLaidOut()
                    && "Find documents".equals(e.getContentDescription()), restored -> {
                assertEquals("field notes", restored.getText().toString());
                assertEquals(9, restored.getSelectionStart());
                assertEquals(2, restored.getSelectionEnd());
                assertFalse("returning to Library must not start a new editing visit", restored.hasFocus());
            });
        }
    }

    private static UiAutomation observingAutomation(Instrumentation runner) {
        // The no-argument overload suppresses enabled services, including TalkBack.
        UiAutomation observer = runner.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
        assertNotNull("could not connect the accessibility observer", observer);
        return observer;
    }

    /** The fixture owner names the installed system document picker. Never select or grant a document. */
    @Test public void cancelSystemPickerReturnsToTheSameLibraryWithoutAnError() {
        Instrumentation runner = InstrumentationRegistry.getInstrumentation();
        String picker = InstrumentationRegistry.getArguments().getString("alldocLibrary.systemPickerPackage");
        org.junit.Assume.assumeTrue("requires the arranged system picker", picker != null && !picker.isEmpty());
        assertNotEquals(runner.getTargetContext().getPackageName(), picker);
        UiAutomation observer = observingAutomation(runner);
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", tab -> assertTrue(tab.performClick()));
            whenVisible(window, EditText.class, e -> e.hasWindowFocus()
                    && "Find documents".equals(e.getContentDescription()), e -> assertFalse(e.hasFocus()));
            AtomicReference<Activity> original = new AtomicReference<>();
            window.onActivity(original::set);
            button(window, "Open a document", b -> assertTrue(b.performClick()));
            long deadline = SystemClock.uptimeMillis() + 5000;
            boolean inPicker = false;
            do {
                AccessibilityNodeInfo root = observer.getRootInActiveWindow();
                if (root != null) {
                    try { inPicker = android.text.TextUtils.equals(picker, root.getPackageName()); }
                    finally { root.recycle(); }
                }
                if (!inPicker) SystemClock.sleep(16);
            } while (!inPicker && SystemClock.uptimeMillis() < deadline);
            assertTrue("did not reach the expected picker; no Back sent", inPicker);
            runner.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
            whenVisible(window, EditText.class, e -> e.hasWindowFocus()
                    && "Find documents".equals(e.getContentDescription()), e -> assertFalse(e.hasFocus()));
            window.onActivity(a -> assertSame(original.get(), a));
        }
    }

    /** No provider or external fixture: this is the guide packaged with the app. */
    @Test public void reopenedBundledGuideSupportsKeyboardPagingAndExposesTheCurrentText() {
        try (ActivityScenario<Activity> window = launchHome()) {
            for (int visit = 0; visit < 2; visit++) {
                activateReaderButtonFromKeyboard(window, "Open Office guide example");
                accessibleTextStartsWith(window, "AllDoc field guide");
                activateReaderButtonFromKeyboard(window, "Next text");
                accessibleTextStartsWith(window, "Normal view scrolls");
                activateReaderButtonFromKeyboard(window, "Previous text");
                accessibleTextStartsWith(window, "AllDoc field guide");
                activateReaderButtonFromKeyboard(window, "Back to Home");
            }
            button(window, "Open Office guide example", b -> assertTrue(b.hasWindowFocus()));
        }
    }

    private static void accessibleTextStartsWith(ActivityScenario<Activity> window, String prefix) {
        whenVisible(window, android.widget.TextView.class,
                v -> v.hasWindowFocus() && v.getText().toString().startsWith(prefix), body -> {
            AccessibilityNodeInfo node = body.createAccessibilityNodeInfo();
            try {
                assertTrue(node.isVisibleToUser());
                assertNotNull(node.getText());
                assertTrue(node.getText().toString().startsWith(prefix));
            } finally { node.recycle(); }
        });
    }

    // Traverse the real window. Direct requestFocus/performClick would let an unreachable
    // control pass. Bound the search by this window's focusable population, not a fixed tab order.
    private static void tabToReaderButton(ActivityScenario<Activity> window, String name) {
        Instrumentation runner = InstrumentationRegistry.getInstrumentation();
        int[] budget = new int[1];
        button(window, name, b -> {
            assertTrue(b.hasWindowFocus() && b.isShown() && b.isEnabled() && b.isFocusable());
            // Include keyboard targets even when the first Tab exits touch mode.
            java.util.ArrayList<View> targets = new java.util.ArrayList<>();
            b.getRootView().addFocusables(targets, View.FOCUS_FORWARD, View.FOCUSABLES_ALL);
            budget[0] = targets.size() + 2;
        });
        AtomicBoolean reached = new AtomicBoolean();
        while (true) {
            window.onActivity(activity -> {
                assertTrue("guide window lost focus", activity.hasWindowFocus());
                View current = activity.getCurrentFocus();
                reached.set(current instanceof Button && current.isShown() && current.isEnabled()
                        && name.contentEquals(((Button) current).getText()));
            });
            if (reached.get()) return;
            assertTrue("Tab traversal could not reach " + name, budget[0]-- > 0);
            runner.sendKeyDownUpSync(KeyEvent.KEYCODE_TAB);
            runner.waitForIdleSync();
        }
    }

    private static void activateReaderButtonFromKeyboard(ActivityScenario<Activity> window, String name) {
        tabToReaderButton(window, name);
        button(window, name, b -> {
            assertTrue(b.hasWindowFocus() && b.getRootView().findFocus() == b);
            AccessibilityNodeInfo node = b.createAccessibilityNodeInfo();
            try {
                assertTrue(node.isVisibleToUser() && node.isEnabled() && node.isFocused());
                assertTrue(node.getActionList().contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK));
            } finally { node.recycle(); }
        });
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER);
    }

    /** Use the already-indexed native/documents/fixtures/repeated-cells.ods on the owner's target. */
    @Test public void worksheetGridKeyboardKeepsTheSelectedAddressAcrossTextAndSheetChanges() {
        String row = InstrumentationRegistry.getArguments().getString("alldocLibrary.repeatedOdsRow");
        org.junit.Assume.assumeTrue("requires the existing uniquely captioned repeated-cells ODS", row != null);
        assertFalse(row.isEmpty());
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", tab -> assertTrue(tab.performClick()));
            documentRow(window, row, v -> assertTrue(v.hasWindowFocus() && v.performClick()));
            activateReaderButtonFromKeyboard(window, "Worksheet grid");
            accessibleTextStartsWith(window, "Sheet 1: Repeated values");
            activateReaderButtonFromKeyboard(window, "Cell B1: Value");
            button(window, "Selected: Cell B1: Value", b -> assertTrue(b.isEnabled()));
            whenVisible(window, android.widget.TextView.class,
                    v -> "Selected cell value".equals(v.getHint()), value -> {
                assertTrue(value.isTextSelectable());
                AccessibilityNodeInfo node = value.createAccessibilityNodeInfo();
                try {
                    assertTrue(node.isVisibleToUser());
                    assertEquals("Value", String.valueOf(node.getText()));
                } finally { node.recycle(); }
            });
            activateReaderButtonFromKeyboard(window, "Text preview");
            activateReaderButtonFromKeyboard(window, "Worksheet grid");
            button(window, "Selected: Cell B1: Value", b -> assertTrue(b.isEnabled()));
            activateReaderButtonFromKeyboard(window, "Next sheet");
            accessibleTextStartsWith(window, "Sheet 2: After preview capacity");
            whenVisible(window, android.widget.TextView.class,
                    v -> "No decoded cell values on this sheet.".contentEquals(v.getText()), message ->
                            assertNull(find(message.getRootView(), android.widget.TextView.class,
                                    v -> "Selected cell value".equals(v.getHint()))));
            activateReaderButtonFromKeyboard(window, "Previous sheet");
            button(window, "Selected: Cell A1: Value", b -> assertTrue(b.isEnabled()));
            activateReaderButtonFromKeyboard(window, "Back to Home");
            documentRow(window, row, v -> assertTrue(v.hasWindowFocus()));
        }
    }

    // Read the actual native status after keyboard activation; do not move focus to it.
    private static String visibleWorksheetLocation(ActivityScenario<Activity> window, int percent, String prior) {
        AtomicReference<String> result = new AtomicReference<>();
        whenVisible(window, android.widget.TextView.class, v -> {
            String text = v.getText().toString();
            return v.hasWindowFocus() && text.startsWith("Viewport Cell ") && text.endsWith(" · " + percent + "%")
                    && !text.equals(prior) && v.getLayout() != null;
        }, status -> {
            String text = status.getText().toString();
            android.text.Layout layout = status.getLayout();
            int last = layout.getLineForOffset(text.length() - 1);
            assertEquals("final zoom digit clipped", 0, layout.getEllipsisCount(last));
            Rect visible = new Rect();
            assertTrue(status.getLocalVisibleRect(visible));
            assertTrue("location extends below the visible label",
                    status.getTotalPaddingTop() + layout.getLineBottom(last) - status.getScrollY() <= visible.bottom);
            AccessibilityNodeInfo node = status.createAccessibilityNodeInfo();
            try {
                assertTrue(node.isVisibleToUser());
                assertEquals(text, String.valueOf(node.getText()));
            } finally { node.recycle(); }
            result.set(text);
        });
        return result.get();
    }

    /** Same indexed workbook; a grid-capable window with room for the viewport label. */
    @Test public void worksheetKeyboardZoomAndPanExposeLocationIndependentlyOfSelection() {
        String row = InstrumentationRegistry.getArguments().getString("alldocLibrary.repeatedOdsRow");
        org.junit.Assume.assumeTrue("requires the existing repeated-cells ODS", row != null);
        assertFalse(row.isEmpty());
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", tab -> assertTrue(tab.performClick()));
            documentRow(window, row, v -> assertTrue(v.hasWindowFocus() && v.performClick()));
            activateReaderButtonFromKeyboard(window, "Worksheet grid");
            assertEquals("Viewport Cell A1 · 100%", visibleWorksheetLocation(window, 100, null));
            activateReaderButtonFromKeyboard(window, "Cell B1: Value");
            activateReaderButtonFromKeyboard(window, "Zoom in");
            String zoomed = visibleWorksheetLocation(window, 150, null);
            activateReaderButtonFromKeyboard(window, "Pan right");
            String panned = visibleWorksheetLocation(window, 150, zoomed);
            activateReaderButtonFromKeyboard(window, "Pan left");
            assertEquals(zoomed, visibleWorksheetLocation(window, 150, panned));
            activateReaderButtonFromKeyboard(window, "Zoom out");
            assertEquals("Viewport Cell A1 · 100%", visibleWorksheetLocation(window, 100, null));
            button(window, "Selected: Cell B1: Value", b -> assertTrue(b.isShown()));
            activateReaderButtonFromKeyboard(window, "Back to Home");
            documentRow(window, row, v -> assertTrue(v.hasWindowFocus()));
        }
    }

    /** Same indexed ODS and roomy grid. Use painted cell bounds, not the first decoded entry. */
    @Test public void worksheetKeyboardClearsSelectionAndSelectsTheFirstVisibleCell() {
        String row = InstrumentationRegistry.getArguments().getString("alldocLibrary.repeatedOdsRow");
        org.junit.Assume.assumeTrue("requires the existing repeated-cells ODS", row != null);
        assertFalse(row.isEmpty());
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", tab -> assertTrue(tab.performClick()));
            documentRow(window, row, v -> assertTrue(v.hasWindowFocus() && v.performClick()));
            activateReaderButtonFromKeyboard(window, "Worksheet grid");
            activateReaderButtonFromKeyboard(window, "Cell B1: Value");
            button(window, "Selected: Cell B1: Value", b -> assertTrue(b.isShown()));
            activateReaderButtonFromKeyboard(window, "Clear cell selection");
            button(window, "Select first visible cell", b -> assertNull(find(b.getRootView(),
                    android.widget.TextView.class, v -> "Selected cell value".equals(v.getHint()))));
            String origin = visibleWorksheetLocation(window, 100, null);
            activateReaderButtonFromKeyboard(window, "Pan right");
            String panned = visibleWorksheetLocation(window, 100, origin);
            AtomicReference<String> first = new AtomicReference<>();
            button(window, "Select first visible cell", b -> {
                Rect best = null;
                for (View v : b.getRootView().getTouchables()) {
                    if (!(v instanceof Button) || !v.isShown()) continue;
                    String caption = ((Button) v).getText().toString();
                    if (!caption.startsWith("Cell ")) continue;
                    Rect rect = new Rect();
                    if (!v.getGlobalVisibleRect(rect) || rect.isEmpty()) continue;
                    if (best == null || rect.top < best.top || (rect.top == best.top && rect.left < best.left)) {
                        best = rect;
                        first.set(caption);
                    }
                }
                assertNotNull("no visible worksheet cells after pan", first.get());
                assertNotEquals("Cell A1: Value", first.get());
            });
            activateReaderButtonFromKeyboard(window, "Select first visible cell");
            button(window, "Selected: " + first.get(), b -> assertTrue(b.isShown()));
            assertEquals(panned, visibleWorksheetLocation(window, 100, null));
            whenVisible(window, android.widget.TextView.class,
                    v -> "Selected cell value".equals(v.getHint()), value -> {
                assertTrue(value.isTextSelectable());
                assertEquals("Value", value.getText().toString());
            });
            activateReaderButtonFromKeyboard(window, "Back to Home");
            documentRow(window, row, v -> assertTrue(v.hasWindowFocus()));
        }
    }

    /** Same indexed ODS, in an already arranged window with room for a value but not the grid. */
    @Test public void compactWorksheetShowsASelectableValueWithoutGridControls() {
        String row = InstrumentationRegistry.getArguments().getString("alldocLibrary.compactRepeatedOdsRow");
        org.junit.Assume.assumeTrue("requires compact viewport and indexed repeated-cells ODS", row != null);
        assertFalse(row.isEmpty());
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", tab -> assertTrue(tab.performClick()));
            documentRow(window, row, v -> assertTrue(v.hasWindowFocus() && v.performClick()));
            activateReaderButtonFromKeyboard(window, "Worksheet grid");
            accessibleTextStartsWith(window, "Sheet 1: Repeated values");
            whenVisible(window, android.widget.TextView.class,
                    v -> "Selected cell value".equals(v.getHint()) && "Value".contentEquals(v.getText()), value -> {
                assertNull("fixture must exercise the compact body", find(value.getRootView(), Button.class,
                        b -> "Zoom in".contentEquals(b.getText())));
                assertTrue(value.isTextSelectable());
                android.os.Bundle range = new android.os.Bundle();
                range.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 1);
                range.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, 4);
                assertTrue(value.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, range));
                AccessibilityNodeInfo node = value.createAccessibilityNodeInfo();
                try {
                    assertTrue(node.isVisibleToUser());
                    assertEquals("Value", String.valueOf(node.getText()));
                    assertEquals(1, node.getTextSelectionStart());
                    assertEquals(4, node.getTextSelectionEnd());
                } finally { node.recycle(); }
            });
            activateReaderButtonFromKeyboard(window, "Next sheet");
            whenVisible(window, android.widget.TextView.class,
                    v -> "No decoded cell values on this sheet.".contentEquals(v.getText()), message ->
                            assertNull(find(message.getRootView(), android.widget.TextView.class,
                                    v -> "Selected cell value".equals(v.getHint()))));
            activateReaderButtonFromKeyboard(window, "Text preview");
            activateReaderButtonFromKeyboard(window, "Back to Home");
            documentRow(window, row, v -> assertTrue(v.hasWindowFocus()));
        }
    }

    /** Original-colors office-guide.pdf, already indexed under a unique caption on the owner's target. */
    @Test public void systemBackFromTheSecondRenderedPdfPageRestoresLibrary() throws Exception {
        org.junit.Assume.assumeTrue("requires the system Back bridge", android.os.Build.VERSION.SDK_INT >= 33);
        String row = InstrumentationRegistry.getArguments().getString("alldocLibrary.officeGuidePdfRow");
        org.junit.Assume.assumeTrue("requires the prearranged three-page office guide", row != null);
        assertFalse(row.isEmpty());
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", tab -> assertTrue(tab.performClick()));
            AtomicReference<Activity> original = new AtomicReference<>();
            window.onActivity(original::set);
            documentRow(window, row, b -> assertTrue(b.hasWindowFocus() && b.performClick()));
            int blue = Color.rgb(31, 92, 117), rust = Color.rgb(143, 59, 41);
            byte[] first = awaitOfficeGuidePage(window, 1, blue);
            activateReaderButtonFromKeyboard(window, "Next");
            byte[] second = awaitOfficeGuidePage(window, 2, rust);
            activateReaderButtonFromKeyboard(window, "Previous");
            assertArrayEquals("first page pixels after Previous", first, awaitOfficeGuidePage(window, 1, blue));
            activateReaderButtonFromKeyboard(window, "Next");
            assertArrayEquals("second page pixels after Next", second, awaitOfficeGuidePage(window, 2, rust));
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
            whenVisible(window, EditText.class, e -> e.hasWindowFocus()
                    && "Find documents".equals(e.getContentDescription()), e -> assertFalse(e.hasFocus()));
            documentRow(window, row, b -> assertTrue(b.isShown()));
            window.onActivity(a -> assertSame(original.get(), a));

            // Reopen the same indexed file. The page and its visible Back belong to a new visit.
            documentRow(window, row, b -> assertTrue(b.hasWindowFocus() && b.performClick()));
            assertArrayEquals("reopened first page pixels", first, awaitOfficeGuidePage(window, 1, blue));
            activateReaderButtonFromKeyboard(window, "Back");
            documentRow(window, row, b -> assertTrue(b.isShown() && b.hasWindowFocus()));
            window.onActivity(a -> assertSame(original.get(), a));
        }
    }

    /** A prearranged short landscape viewport (e.g. 640 by 160 dp at normal font). */
    @Test public void compactPdfFitKeepsTheWholePageBelowKeyboardPagingControls() throws Exception {
        String row = InstrumentationRegistry.getArguments().getString("alldocLibrary.compactGuidePdfRow");
        org.junit.Assume.assumeTrue("requires the compact original-colors office guide fixture", row != null);
        assertFalse(row.isEmpty());
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", tab -> assertTrue(tab.performClick()));
            documentRow(window, row, b -> assertTrue(b.hasWindowFocus() && b.performClick()));
            int blue = Color.rgb(31, 92, 117);
            byte[] first = awaitOfficeGuidePage(window, 1, blue);
            whenVisible(window, ImageView.class, image -> guideFit(image)
                    && image.getDrawable() instanceof android.graphics.drawable.BitmapDrawable, image -> {
                View root = image.getRootView();
                float density = image.getResources().getDisplayMetrics().density;
                Rect page = new Rect();
                assertTrue(image.getGlobalVisibleRect(page));
                assertEquals(image.getHeight(), page.height());
                assertEquals(image.getWidth(), page.width());
                assertTrue("Fit must leave room for the page", page.height() >= 88 * density);
                for (String caption : new String[]{"Back", "Previous", "Next"}) {
                    Button control = find(root, Button.class, b -> caption.contentEquals(b.getText()));
                    assertNotNull(caption, control);
                    Rect bounds = new Rect();
                    assertTrue(control.getGlobalVisibleRect(bounds));
                    assertTrue("compact header sits above the page: " + caption, bounds.bottom <= page.top);
                    assertTrue("full target: " + caption,
                            bounds.width() >= 48 * density && bounds.height() >= 48 * density);
                }
            });
            activateReaderButtonFromKeyboard(window, "Next");
            awaitOfficeGuidePage(window, 2, Color.rgb(143, 59, 41));
            activateReaderButtonFromKeyboard(window, "Previous");
            assertArrayEquals(first, awaitOfficeGuidePage(window, 1, blue));
            activateReaderButtonFromKeyboard(window, "Back");
            documentRow(window, row, b -> assertTrue(b.hasWindowFocus()));
        }
    }

    /** A matching zoom-enabled package in the short landscape guide fixture. */
    @Test public void compactPdfKeyboardZoomKeepsPanTargetsBesideTheCrop() throws Exception {
        String row = InstrumentationRegistry.getArguments().getString("alldocLibrary.compactZoomGuidePdfRow");
        org.junit.Assume.assumeTrue("requires the compact original-colors zoom fixture", row != null);
        assertFalse(row.isEmpty());
        int blue = Color.rgb(31, 92, 117);
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", tab -> assertTrue(tab.performClick()));
            documentRow(window, row, b -> assertTrue(b.hasWindowFocus() && b.performClick()));
            int[] fit = new int[2], tile = new int[2];
            byte[] before = awaitPdfFrame(window, "PDF · Page 1 of 3", LibrarySearchInstrumentationTest::guideFit, bitmap -> {
                fit[0] = bitmap.getWidth();
                fit[1] = bitmap.getHeight();
                return OfficeGuidePixels.fingerprint(fit[0], fit[1], blue, rows(bitmap));
            });
            activateReaderButtonFromKeyboard(window, "Zoom in");
            awaitPdfFrame(window, "Page 1 · 2×", image -> guideDetailFitsClip(image, fit), bitmap -> {
                tile[0] = bitmap.getWidth();
                tile[1] = bitmap.getHeight();
                return OfficeGuidePixels.checkDetail(fit[0], fit[1], tile[0], tile[1],
                        (2 * fit[1] - tile[1]) / 2, blue, rows(bitmap));
            });
            assertZoomedGuideStatus(window);
            whenVisible(window, ImageView.class, image -> guideDetailFitsClip(image, fit)
                    && image.getDrawable() instanceof android.graphics.drawable.BitmapDrawable, image -> {
                View clip = (View) image.getParent();
                Rect area = new Rect();
                assertTrue(clip.getGlobalVisibleRect(area));
                float density = image.getResources().getDisplayMetrics().density;
                for (String label : new String[]{"Pan left", "Pan right", "Pan up", "Pan down"}) {
                    Button pan = find(image.getRootView(), Button.class, b -> label.contentEquals(b.getText()));
                    assertNotNull(label, pan);
                    Rect target = new Rect();
                    assertTrue(pan.getGlobalVisibleRect(target));
                    assertTrue(label, target.left >= area.right && target.width() >= 48 * density
                            && target.height() >= 48 * density);
                }
            });
            int top = Math.max(0, (2 * fit[1] - tile[1]) / 2 - tile[1] / 2);
            panGuide(window, "Pan up", fit, tile, top, blue);
            activateReaderButtonFromKeyboard(window, "Fit page");
            assertArrayEquals("Fit after compact zoom", before, awaitOfficeGuidePage(window, 1, blue));
        }
    }

    /** Roomy detail-capable window, original colors, the owner's already-indexed office-guide.pdf. */
    @Test public void keyboardPdfZoomAndPanShowTheRequestedCropAndRestoreFit() throws Exception {
        String row = InstrumentationRegistry.getArguments().getString("alldocLibrary.zoomOfficeGuidePdfRow");
        org.junit.Assume.assumeTrue("requires the prearranged zoom fixture", row != null);
        assertFalse(row.isEmpty());
        int blue = Color.rgb(31, 92, 117);
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", tab -> assertTrue(tab.performClick()));
            documentRow(window, row, b -> assertTrue(b.hasWindowFocus() && b.performClick()));
            int[] fit = new int[2], tile = new int[2];
            byte[] before = openZoomedGuide(window, blue, fit, tile);
            int limit = 2 * fit[1] - tile[1], step = tile[1] / 2;
            int top = Math.max(0, limit / 2 - step);
            int edge = Math.round(2 * fit[1] * (220f / 800));
            assertTrue("fixture must expose the banner edge after Pan up",
                    limit / 2 - top >= 8 && edge - top >= 8 && top + tile[1] - edge >= 8);
            panGuide(window, "Pan up", fit, tile, top, blue);
            assertZoomedGuideStatus(window);
            byte[] bottom;
            do {
                top = Math.min(limit, top + step);
                bottom = panGuide(window, "Pan down", fit, tile, top, blue);
            } while (top < limit);
            // Loading also disables pan, so check the ready heading, image and reverse direction.
            assertZoomedGuideStatus(window);
            button(window, "Pan down", b -> {
                assertFalse("no downward move past the page", b.isEnabled());
                AccessibilityNodeInfo node = b.createAccessibilityNodeInfo();
                try {
                    assertTrue(node.isVisibleToUser());
                    assertFalse(node.isEnabled());
                } finally { node.recycle(); }
            });
            panGuide(window, "Pan up", fit, tile, Math.max(0, limit - step), blue);
            assertArrayEquals("return to the lower reading position", bottom,
                    panGuide(window, "Pan down", fit, tile, limit, blue));
            activateReaderButtonFromKeyboard(window, "Fit page");
            assertArrayEquals("Fit after regional rendering", before, awaitOfficeGuidePage(window, 1, blue));
            whenVisible(window, ImageView.class, v -> v.getWidth() >= 64 && guideFit(v)
                    && v.getDrawable() instanceof android.graphics.drawable.BitmapDrawable,
                    image -> assertDormantPdfRetry((ViewGroup) image.getParent()));
            activateReaderButtonFromKeyboard(window, "Back");
            documentRow(window, row, b -> assertTrue(b.isShown() && b.hasWindowFocus()));
        }
    }

    private static byte[] openZoomedGuide(ActivityScenario<Activity> window, int blue, int[] fit, int[] tile)
            throws Exception {
        byte[] before = awaitPdfFrame(window, "PDF · Page 1 of 3", LibrarySearchInstrumentationTest::guideFit, bitmap -> {
            int w = bitmap.getWidth(), h = bitmap.getHeight();
            byte[] digest = OfficeGuidePixels.fingerprint(w, h, blue, rows(bitmap));
            fit[0] = w;
            fit[1] = h;
            return digest;
        });
        whenVisible(window, ImageView.class, v -> v.getWidth() >= 64 && guideFit(v)
                && v.getDrawable() instanceof android.graphics.drawable.BitmapDrawable,
                image -> assertDormantPdfRetry((ViewGroup) image.getParent()));
        activateReaderButtonFromKeyboard(window, "Zoom in");
        awaitPdfFrame(window, "Page 1 · 2×", v -> guideDetailFitsClip(v, fit), bitmap -> {
            int w = bitmap.getWidth(), h = bitmap.getHeight();
            OfficeGuidePixels.checkDetail(fit[0], fit[1], w, h, (2 * fit[1] - h) / 2, blue, rows(bitmap));
            tile[0] = w;
            tile[1] = h;
            return true;
        });
        assertZoomedGuideStatus(window);
        return before;
    }

    /** Leave a displayed crop directly: fitting the page first would mask a stuck Library return. */
    @Test public void keyboardBackFromZoomedPdfRestoresTheIndexedLibrary() throws Exception {
        String row = InstrumentationRegistry.getArguments().getString("alldocLibrary.zoomOfficeGuidePdfRow");
        org.junit.Assume.assumeTrue("requires the indexed original-color office guide and zoom-capable window", row != null);
        assertFalse(row.isEmpty());
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", tab -> assertTrue(tab.performClick()));
            AtomicReference<Activity> original = new AtomicReference<>();
            window.onActivity(original::set);
            documentRow(window, row, b -> assertTrue(b.hasWindowFocus() && b.performClick()));
            int blue = Color.rgb(31, 92, 117);
            byte[] fit = openZoomedGuide(window, blue, new int[2], new int[2]);
            activateReaderButtonFromKeyboard(window, "Back");
            documentRow(window, row, restored -> {
                AccessibilityNodeInfo node = restored.createAccessibilityNodeInfo();
                try {
                    assertTrue(node.isVisibleToUser() && node.isEnabled() && node.isClickable());
                    assertNotNull(node.getContentDescription());
                } finally { node.recycle(); }
                assertNull(find(restored.getRootView(), Button.class, b -> "Fit page".contentEquals(b.getText())));
                assertTrue(restored.hasWindowFocus() && restored.performClick());
            });
            assertArrayEquals("reopened guide must show the fitted first page", fit, awaitOfficeGuidePage(window, 1, blue));
            window.onActivity(a -> assertSame(original.get(), a));
        }
    }

    /** Existing original-color mixed-reference.pdf row on the retained stock renderer/configuration. */
    @Test public void fittedMixedPdfMatchesRetainedStockPixels() throws Exception {
        String row = InstrumentationRegistry.getArguments().getString("alldocLibrary.stockMixedPdfRow");
        org.junit.Assume.assumeTrue("requires the indexed retained mixed-reference.pdf fixture", row != null);
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", tab -> assertTrue(tab.performClick()));
            documentRow(window, row, b -> assertTrue(b.hasWindowFocus() && b.performClick()));
            awaitPdfFrame(window, "PDF · Page 1 of 1", v -> v.getWidth() == v.getHeight()
                    && (v.getWidth() == 128 || v.getWidth() == 256), bitmap -> {
                OfficeGuidePixels.assertStockMixedFit(bitmap.getWidth(), bitmap.getHeight(), rows(bitmap));
                return true;
            });
            activateReaderButtonFromKeyboard(window, "Back");
            documentRow(window, row, b -> assertTrue(b.isShown() && b.hasWindowFocus()));
        }
    }

    /** Existing scan.pdf and mixed.pdf rows; Dark reading, paper and tint off. No settings or grants changed. */
    @Test public void darkReadingPreservesScannedColorsThroughKeyboardZoomAndPan() throws Exception {
        android.os.Bundle args = InstrumentationRegistry.getArguments();
        String reference = args.getString("alldocLibrary.darkScanUri");
        String scan = args.getString("alldocLibrary.darkScanRow"), mixed = args.getString("alldocLibrary.darkMixedRow");
        org.junit.Assume.assumeTrue("requires the dark scan fixture", scan != null || mixed != null || reference != null);
        assertNotNull("supply the existing scan read grant", reference);
        assertTrue("both indexed rows are required", scan != null && mixed != null && !scan.isEmpty()
                && !mixed.isEmpty() && !scan.equals(mixed));
        try (ActivityScenario<Activity> window = launchHome(); StockPage stock = StockPage.open(reference, StockFixture.SCAN)) {
            button(window, "Library", tab -> assertTrue(tab.performClick()));
            // An authored-only build can display the scan perfectly. First prove that dark
            // paper/ink really reached an eligible PDF in this same activity.
            documentRow(window, mixed, b -> assertTrue(b.hasWindowFocus() && b.performClick()));
            awaitPdfFrame(window, "PDF · Page 1 of 1", LibrarySearchInstrumentationTest::dividerFitsBody, bitmap -> {
                OfficeGuidePixels.checkDarkMixed(bitmap.getWidth(), rows(bitmap));
                return true;
            });
            activateReaderButtonFromKeyboard(window, "Back");
            documentRow(window, scan, b -> assertTrue(b.hasWindowFocus() && b.performClick()));
            int[] fit = awaitPdfFrame(window, "PDF · Page 1 of 1", LibrarySearchInstrumentationTest::dividerFitsBody, bitmap -> {
                int side = bitmap.getWidth();
                OfficeGuidePixels.checkScanSwatches(side, rows(bitmap));
                stock.assertRegion(side, side, 0, 0, bitmap);
                return new int[]{side, side};
            });
            activateReaderButtonFromKeyboard(window, "Zoom in");
            int full = Math.multiplyExact(fit[0], 2);
            int[] tile = awaitPdfFrame(window, "Page 1 · 2×", v -> guideDetailFitsClip(v, fit), bitmap -> {
                int w = bitmap.getWidth(), h = bitmap.getHeight();
                stock.assertRegion(full, full, (full - w) / 2, (full - h) / 2, bitmap);
                return new int[]{w, h};
            });
            int w = tile[0], h = tile[1], x = (full - w) / 2, y = (full - h) / 2;
            boolean horizontal = full - w >= full - h;
            int nextX = horizontal ? Math.min(full - w, x + w / 2) : x;
            int nextY = horizontal ? y : Math.min(full - h, y + h / 2);
            assertTrue("fixture needs a visibly different scan crop", nextX - x >= 8 || nextY - y >= 8);
            activateReaderButtonFromKeyboard(window, horizontal ? "Pan right" : "Pan down");
            awaitPdfFrame(window, "Page 1 · 2×", v -> guideDetailFitsClip(v, fit) && v.getWidth() == w
                    && v.getHeight() == h, bitmap -> {
                stock.assertRegion(full, full, nextX, nextY, bitmap);
                return true;
            });
            activateReaderButtonFromKeyboard(window, "Fit page");
            awaitPdfFrame(window, "PDF · Page 1 of 1", v -> dividerFitsBody(v) && v.getWidth() == fit[0], bitmap -> {
                stock.assertRegion(fit[0], fit[1], 0, 0, bitmap);
                return true;
            });
            activateReaderButtonFromKeyboard(window, "Back");
            documentRow(window, scan, b -> assertTrue(b.hasWindowFocus()));
        }
    }

    /** Owner's indexed original-color guide and existing read grant; no picker or grant changes. */
    @Test public void keyboardPanAcrossBothAxesMatchesTheStockPdfPage() throws Exception {
        checkGuidePan("alldocLibrary.twoAxisGuideRow", false);
    }

    @Test public void narrowPdfReaderSharesThePagerColumnsForKeyboardZoom() throws Exception {
        checkGuidePan("alldocLibrary.narrowTwoAxisGuideRow", true);
    }

    private static void checkGuidePan(String rowArg, boolean splitHeader) throws Exception {
        android.os.Bundle args = InstrumentationRegistry.getArguments();
        String row = args.getString(rowArg);
        org.junit.Assume.assumeTrue("requires the two-axis guide window", row != null);
        String reference = args.getString("alldocLibrary.twoAxisGuideUri");
        assertNotNull("supply the existing guide read grant", reference);
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", tab -> assertTrue(tab.performClick()));
            documentRow(window, row, b -> assertTrue(b.hasWindowFocus() && b.performClick()));
            int blue = Color.rgb(31, 92, 117);
            int[] fit = new int[2];
            byte[] original = awaitPdfFrame(window, "PDF · Page 1 of 3", LibrarySearchInstrumentationTest::guideFit, bitmap -> {
                fit[0] = bitmap.getWidth();
                fit[1] = bitmap.getHeight();
                return OfficeGuidePixels.fingerprint(fit[0], fit[1], blue, rows(bitmap));
            });
            if (splitHeader) assertSplitFitHeader(window);
            try (StockPage stock = StockPage.open(reference, StockFixture.GUIDE)) {
                activateReaderButtonFromKeyboard(window, "Zoom in");
                int[] tile = awaitPdfFrame(window, "Page 1 · 2×", v -> guideDetailFitsClip(v, fit), bitmap -> {
                    int w = bitmap.getWidth(), h = bitmap.getHeight();
                    stock.assertRegion(2 * fit[0], 2 * fit[1], (2 * fit[0] - w) / 2, (2 * fit[1] - h) / 2, bitmap);
                    return new int[]{w, h};
                });
                int dx = tile[0] / 2, dy = tile[1] / 2;
                int right = 2 * fit[0] - tile[0], bottom = 2 * fit[1] - tile[1];
                assertTrue("fixture must pan on both axes", right >= 8 && bottom >= 8 && dx > 0 && dy > 0);
                int x = right / 2, y = bottom / 2;
                while (x > 0) {
                    x = Math.max(0, x - dx);
                    panAndCompare(window, fit, stock, tile, "Pan left", x, y);
                }
                while (y > 0) {
                    y = Math.max(0, y - dy);
                    panAndCompare(window, fit, stock, tile, "Pan up", x, y);
                }
                while (x < right) {
                    x = Math.min(right, x + dx);
                    panAndCompare(window, fit, stock, tile, "Pan right", x, y);
                }
                while (x > 0) {
                    x = Math.max(0, x - dx);
                    panAndCompare(window, fit, stock, tile, "Pan left", x, y);
                }
                panAndCompare(window, fit, stock, tile, "Pan down", 0, Math.min(bottom, dy));
            }
            activateReaderButtonFromKeyboard(window, "Fit page");
            assertArrayEquals(original, awaitOfficeGuidePage(window, 1, blue));
            activateReaderButtonFromKeyboard(window, "Back");
            documentRow(window, row, b -> assertTrue(b.isShown() && b.hasWindowFocus()));
        }
    }

    private static void assertSplitFitHeader(ActivityScenario<Activity> window) {
        button(window, "Zoom in", zoom -> {
            Rect[] rects = new Rect[4];
            String[] labels = {"Back", "Zoom in", "Previous", "Next"};
            for (int i = 0; i < labels.length; i++) {
                String label = labels[i];
                Button target = find(zoom.getRootView(), Button.class, b -> label.contentEquals(b.getText()));
                assertNotNull(label, target);
                Rect rect = new Rect();
                assertTrue(label, target.getGlobalVisibleRect(rect));
                assertEquals(label, target.getWidth(), rect.width());
                assertEquals(label, target.getHeight(), rect.height());
                if (i < 2) {
                    assertTrue(label, target.isEnabled() && target.isFocusable());
                    float min = 48 * target.getResources().getDisplayMetrics().density;
                    assertTrue(label, rect.width() >= min && rect.height() >= min);
                    android.text.Layout text = target.getLayout();
                    assertNotNull(label, text);
                    assertEquals(label, 1, text.getLineCount());
                    assertEquals(label, 0, text.getEllipsisCount(0));
                }
                rects[i] = rect;
            }
            assertTrue(rects[0].right < rects[1].left);
            assertEquals(rects[0].top, rects[1].top);
            assertTrue(rects[1].bottom <= rects[2].top);
            for (int i = 0; i < 2; i++) {
                assertEquals(labels[i], rects[i + 2].left, rects[i].left);
                assertEquals(labels[i], rects[i + 2].right, rects[i].right);
            }
        });
    }

    // Stock PdfDocument.renderRegion draws into the tile, not a clipped copy of
    // a whole-page bitmap. Edge glyph pixels can differ between the two paths.
    // The expected origin is derived from the key sequence, never the port's receipt.
    private enum StockFixture {
        GUIDE(2146, 3, 600, 800, "931a3bf2bbae2ff72fdc96f33b37897992e4bfd4317e25d8d6861264235d7c4f"),
        SCAN(774, 1, 128, 128, "20a59fa2a34458cce43d01a961690a133363a9cd88bd8003121e33c9f0505ba1");

        final int bytes, pages, width, height;
        final String sha256;
        StockFixture(int bytes, int pages, int width, int height, String sha256) {
            this.bytes = bytes; this.pages = pages; this.width = width; this.height = height; this.sha256 = sha256;
        }
    }

    private static final class StockPage implements AutoCloseable {
        final StockFixture fixture;
        final android.graphics.pdf.PdfRenderer doc;
        final android.graphics.pdf.PdfRenderer.Page page;
        private Bitmap expected;
        private int lastX = -1, lastY = -1, lastWidth, lastHeight;

        private StockPage(android.graphics.pdf.PdfRenderer doc, StockFixture fixture) {
            this.doc = doc;
            this.fixture = fixture;
            assertEquals(fixture.pages, doc.getPageCount());
            page = doc.openPage(0);
        }

        static StockPage open(String reference, StockFixture fixture) throws Exception {
            android.net.Uri uri = android.net.Uri.parse(reference);
            assertEquals("content", uri.getScheme());
            android.content.Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
            assertEquals(android.content.pm.PackageManager.PERMISSION_GRANTED, context.checkUriPermission(uri,
                    android.os.Process.myPid(), android.os.Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION));
            android.os.ParcelFileDescriptor fd = context.getContentResolver().openFileDescriptor(uri, "r");
            assertNotNull(fd);
            android.graphics.pdf.PdfRenderer renderer;
            try {
                try (java.io.FileInputStream in = new android.os.ParcelFileDescriptor.AutoCloseInputStream(
                        android.os.ParcelFileDescriptor.dup(fd.getFileDescriptor()))) {
                    byte[] data = new byte[fixture.bytes]; // Only the bounded, pinned authored test input.
                    new java.io.DataInputStream(in).readFully(data);
                    assertEquals(-1, in.read());
                    assertEquals(fixture.sha256,
                            String.format(java.util.Locale.ROOT, "%064x", new java.math.BigInteger(1,
                                    java.security.MessageDigest.getInstance("SHA-256").digest(data))));
                    in.getChannel().position(0);
                }
                renderer = new android.graphics.pdf.PdfRenderer(fd); // takes ownership
            } catch (Exception | Error e) { fd.close(); throw e; }
            try { return new StockPage(renderer, fixture); }
            catch (RuntimeException | Error e) { renderer.close(); throw e; }
        }

        void assertRegion(int width, int height, int x, int y, Bitmap tile) {
            int w = tile.getWidth(), h = tile.getHeight();
            assertTrue("bounded stock page", width > 0 && height > 0 && (long) width * height <= 4_000_000);
            assertEquals(fixture.width, page.getWidth());
            assertEquals(fixture.height, page.getHeight());
            assertTrue("crop outside stock page", x >= 0 && y >= 0 && x <= width - w && y <= height - h);
            if (expected == null || width != lastWidth || height != lastHeight
                    || x != lastX || y != lastY || w != expected.getWidth() || h != expected.getHeight()) {
                if (expected != null) expected.recycle();
                expected = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                expected.eraseColor(Color.WHITE);
                android.graphics.Matrix m = new android.graphics.Matrix();
                m.setValues(OfficeGuidePixels.stockRegionMatrix(width, height, page.getWidth(), page.getHeight(), x, y, w, h));
                page.render(expected, null, m, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                lastWidth = width;
                lastHeight = height;
                lastX = x;
                lastY = y;
            }
            OfficeGuidePixels.compareCrop(w, h, x, y, rows(expected), rows(tile));
        }

        @Override public void close() {
            if (expected != null) expected.recycle();
            try { page.close(); } finally { doc.close(); }
        }
    }

    private static void panAndCompare(ActivityScenario<Activity> window, int[] fit, StockPage stock,
            int[] tile, String label, int x, int y) throws Exception {
        activateReaderButtonFromKeyboard(window, label);
        awaitPdfFrame(window, "Page 1 · 2×", v -> guideDetailFitsClip(v, fit)
                && v.getWidth() == tile[0] && v.getHeight() == tile[1], bitmap -> {
            stock.assertRegion(2 * fit[0], 2 * fit[1], x, y, bitmap);
            return true;
        });
        String[] labels = {"Pan left", "Pan right", "Pan up", "Pan down"};
        boolean[] available = {x > 0, x < 2 * fit[0] - tile[0], y > 0, y < 2 * fit[1] - tile[1]};
        for (int i = 0; i < labels.length; i++) {
            String direction = labels[i];
            boolean enabled = available[i];
            button(window, direction, b -> {
                assertEquals(direction, enabled, b.isEnabled());
                AccessibilityNodeInfo node = b.createAccessibilityNodeInfo();
                try {
                    assertTrue(node.isVisibleToUser());
                    assertEquals(direction, enabled, node.isEnabled());
                } finally { node.recycle(); }
            });
        }
    }

    private static void assertZoomedGuideStatus(ActivityScenario<Activity> window) {
        whenVisible(window, android.widget.TextView.class, v -> "Page 1 · 2×".contentEquals(v.getText()), status -> {
            AccessibilityNodeInfo node = status.createAccessibilityNodeInfo();
            try {
                assertTrue(node.isVisibleToUser());
                assertEquals(View.ACCESSIBILITY_LIVE_REGION_NONE, node.getLiveRegion());
                assertEquals("Page 1 · 2×", String.valueOf(node.getText()));
            } finally { node.recycle(); }
            ViewGroup panel = (ViewGroup) status.getParent();
            assertDormantPdfRetry(panel);
            // The failure leaf is retained, but an ordinary pan must not expose it.
            View failure = null;
            for (int i = 0; i < panel.getChildCount(); i++) {
                View child = panel.getChildAt(i);
                if (!(child instanceof ViewGroup)) continue;
                ViewGroup slot = (ViewGroup) child;
                if (slot.getChildCount() != 1) continue;
                View label = slot.getChildAt(0);
                if (label.getAccessibilityLiveRegion() != View.ACCESSIBILITY_LIVE_REGION_POLITE) continue;
                assertNull("one zoom failure slot", failure);
                failure = label;
                assertEquals(View.INVISIBLE, slot.getVisibility());
            }
            assertNotNull("retained zoom failure status", failure);
            assertFalse(failure.isShown());
            assertFalse(panel.getFocusables(View.FOCUS_FORWARD).contains(failure));
            AccessibilityNodeInfo hidden = failure.createAccessibilityNodeInfo();
            try { assertFalse(hidden.isVisibleToUser()); } finally { hidden.recycle(); }
        });
    }

    private static byte[] panGuide(ActivityScenario<Activity> window, String action, int[] fit,
            int[] tile, int top, int banner) throws Exception {
        activateReaderButtonFromKeyboard(window, action);
        return awaitPdfFrame(window, "Page 1 · 2×", v -> guideDetailFitsClip(v, fit)
                && v.getWidth() == tile[0] && v.getHeight() == tile[1], bitmap ->
                OfficeGuidePixels.checkDetail(fit[0], fit[1], tile[0], tile[1], top, banner, rows(bitmap)));
    }

    private static void assertDormantPdfRetry(ViewGroup panel) {
        Button retry = null;
        for (int i = 0; i < panel.getChildCount(); i++) {
            View child = panel.getChildAt(i);
            if (!(child instanceof ViewGroup)) continue;
            ViewGroup slot = (ViewGroup) child;
            if (slot.getChildCount() == 1 && slot.getChildAt(0) instanceof Button) {
                Button candidate = (Button) slot.getChildAt(0);
                if ("Retry page".contentEquals(candidate.getText())) {
                    assertNull("one retained Retry slot", retry);
                    retry = candidate;
                    assertEquals(View.INVISIBLE, slot.getVisibility());
                }
            }
        }
        assertNotNull("retained Retry button", retry);
        assertFalse(retry.isShown());
        assertFalse(retry.isEnabled());
        assertFalse(panel.getFocusables(View.FOCUS_FORWARD).contains(retry));
        AccessibilityNodeInfo dormant = retry.createAccessibilityNodeInfo();
        try { assertFalse(dormant.isVisibleToUser()); }
        finally { dormant.recycle(); }
    }

    private static OfficeGuidePixels.Scanline rows(Bitmap bitmap) {
        int w = bitmap.getWidth();
        return (y, row) -> bitmap.getPixels(row, 0, w, 0, y, w, 1);
    }

    /** Owner-prearranged roomy viewport at 1.5x text; never change the device font setting. */
    @Test public void largeTextFitFailureKeepsThePagerAndFullRetryTarget() throws Exception {
        checkLargeTextDividerFailure("alldocLibrary.roomyLargeTextDividerPdfRow", false);
    }

    @Test public void neighboringPdfFailureKeepsTheDisplayedPageAboveRetry() throws Exception {
        checkLargeTextDividerFailure("alldocLibrary.largeTextDividerWithMarginRow", true);
    }

    private static void checkLargeTextDividerFailure(String rowArg, boolean revisit) throws Exception {
        String row = InstrumentationRegistry.getArguments().getString(rowArg);
        org.junit.Assume.assumeTrue("requires the indexed divider in the large-text fixture", row != null);
        assertFalse(row.isEmpty());
        final String reason = "Could not load page 1: Invalid PDF page.";
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", tab -> assertTrue(tab.performClick()));
            documentRow(window, row, v -> assertTrue(v.hasWindowFocus() && v.performClick()));
            awaitServiceVisibleFailure(window, reason);
            int[] retryHeight = new int[1];
            whenVisible(window, Button.class, b -> "Retry page 1".contentEquals(b.getText()) && b.isEnabled(), retry -> {
                View root = retry.getRootView();
                float density = retry.getResources().getDisplayMetrics().density;
                float font = retry.getResources().getConfiguration().fontScale;
                retryHeight[0] = retry.getHeight();
                assertEquals("fixture text scale", 1.5f, font, 0.01f);
                assertTrue(retry.getHeight() >= (int) Math.ceil((24.0 * font + 16.0) * density));
                assertNotNull("ordinary Fit title", find(root, android.widget.TextView.class,
                        v -> "PDF".contentEquals(v.getText())));
                Button next = find(root, Button.class, b -> "Next".contentEquals(b.getText()));
                assertNotNull(next);
                android.graphics.Rect action = new android.graphics.Rect(), pager = new android.graphics.Rect();
                assertTrue(retry.getGlobalVisibleRect(action) && next.getGlobalVisibleRect(pager));
                assertEquals("Retry is fully visible", retry.getHeight(), action.height());
                assertTrue("pager remains below the failed page", action.bottom <= pager.top);
            });
            activateReaderButtonFromKeyboard(window, "Next");
            int[] side = new int[1];
            whenVisible(window, ImageView.class, LibrarySearchInstrumentationTest::dividerFitsBody,
                    image -> side[0] = image.getWidth());
            Bitmap expected = renderStockDivider(side[0]);
            try {
                assertDividerFrame(window, expected);
                if (!revisit) return;
                Rect shown = new Rect();
                whenVisible(window, ImageView.class, LibrarySearchInstrumentationTest::dividerFitsBody, image -> {
                    assertTrue(image.getGlobalVisibleRect(shown));
                    View body = (View) image.getParent();
                    assertTrue("fixture needs space below the fitted square for Retry",
                            body.getHeight() - image.getBottom() >= retryHeight[0]);
                });
                activateReaderButtonFromKeyboard(window, "Previous");
                awaitServiceVisibleFailure(window, reason);
                assertDividerFrame(window, expected);
                whenVisible(window, ImageView.class, LibrarySearchInstrumentationTest::dividerFitsBody, image -> {
                    Rect retained = new Rect();
                    assertTrue(image.getGlobalVisibleRect(retained));
                    assertEquals("a failure on page 1 must not move page 2", shown, retained);
                    Button retry = find(image.getRootView(), Button.class,
                            b -> "Retry page 1".contentEquals(b.getText()) && b.isEnabled());
                    Rect target = new Rect();
                    assertNotNull(retry);
                    assertTrue(retry.getGlobalVisibleRect(target) && target.top >= retained.bottom);
                });
            } finally { expected.recycle(); }
        }
    }

    // Recovery controls may have their own collapsible slot. Use their common
    // panel rather than assuming Retry is an immediate sibling of Back.
    private static ViewGroup compactRecoveryPanel(Button retry) {
        for (android.view.ViewParent parent = retry.getParent(); parent instanceof ViewGroup; parent = parent.getParent()) {
            ViewGroup group = (ViewGroup) parent;
            if (find(group, Button.class, b -> "Back".contentEquals(b.getText())) != null) return group;
        }
        throw new AssertionError("expected a compact PDF error panel with Back and Retry");
    }

    @Test public void narrowPdfFailureKeepsAReadablePoliteNoticeWithoutButtons() {
        String row = InstrumentationRegistry.getArguments().getString("alldocLibrary.resizableDividerPdfRow");
        org.junit.Assume.assumeTrue("requires the prearranged resizable divider fixture", row != null);
        assertFalse(row.isEmpty());
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", tab -> assertTrue(tab.performClick()));
            documentRow(window, row, v -> assertTrue(v.hasWindowFocus() && v.performClick()));
            int[] prior = new int[2], narrow = new int[2], bounds = new int[2];
            whenVisible(window, Button.class, b -> "Retry page 1".contentEquals(b.getText()), retry -> {
                ViewGroup panel = compactRecoveryPanel(retry);
                Button back = find(panel, Button.class, b -> "Back".contentEquals(b.getText()));
                assertNotNull(back);
                double density = panel.getResources().getDisplayMetrics().density;
                double font = Math.max(1.0, panel.getResources().getConfiguration().fontScale);
                bounds[0] = 5 * (int) Math.ceil(10 * font * density);
                bounds[1] = 2 * (int) Math.ceil(24 * font * density);
                org.junit.Assume.assumeTrue("requires a notice narrower than Back", bounds[0] < back.getWidth());
                View decor = panel.getRootView();
                narrow[0] = decor.getWidth() - panel.getWidth() + bounds[0];
                narrow[1] = decor.getHeight() - panel.getHeight() + bounds[1];
            });
            window.onActivity(a -> {
                prior[0] = a.getWindow().getAttributes().width;
                prior[1] = a.getWindow().getAttributes().height;
            });
            try {
                window.onActivity(a -> a.getWindow().setLayout(narrow[0], narrow[1]));
                whenVisible(window, android.widget.TextView.class, v -> "PDF error".contentEquals(v.getText())
                        && v.getWidth() == bounds[0] && v.getHeight() == bounds[1] && v.getLayout() != null, status -> {
                    Rect visible = new Rect();
                    assertTrue(status.getLocalVisibleRect(visible));
                    android.text.Layout text = status.getLayout();
                    int lines = text.getLineCount();
                    assertTrue(lines > 0 && lines <= 2);
                    for (int line = 0; line < lines; line++) {
                        assertEquals(0, text.getEllipsisCount(line));
                        assertTrue(status.getTotalPaddingLeft() + text.getLineLeft(line) >= visible.left);
                        assertTrue(status.getTotalPaddingLeft() + text.getLineRight(line) <= visible.right);
                    }
                    assertEquals(status.length(), text.getLineEnd(lines - 1));
                    assertTrue(status.getTotalPaddingTop() + text.getLineBottom(lines - 1) <= visible.bottom);
                    assertNull(find(status.getRootView(), Button.class, b ->
                            ("Back".contentEquals(b.getText()) || "Retry page 1".contentEquals(b.getText()))
                                    && b.getGlobalVisibleRect(new Rect())));
                });
                awaitServiceVisibleFailure(window, "PDF error");
            } finally { window.onActivity(a -> a.getWindow().setLayout(prior[0], prior[1])); }
        }
    }

    @Test public void systemBackFromPdfErrorWorksWhenTheButtonNoLongerFits() {
        org.junit.Assume.assumeTrue("requires the system Back bridge", android.os.Build.VERSION.SDK_INT >= 33);
        String row = InstrumentationRegistry.getArguments().getString("alldocLibrary.resizableDividerPdfRow");
        org.junit.Assume.assumeTrue("requires the prearranged resizable divider fixture", row != null);
        assertFalse(row.isEmpty());
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", tab -> assertTrue(tab.performClick()));
            documentRow(window, row, v -> assertTrue(v.hasWindowFocus() && v.performClick()));
            int[] prior = new int[2], backOnly = new int[2], tiny = new int[2];
            AtomicReference<Button> originalBack = new AtomicReference<>(), originalRetry = new AtomicReference<>();
            whenVisible(window, Button.class, b -> "Retry page 1".contentEquals(b.getText()), retry -> {
                ViewGroup panel = compactRecoveryPanel(retry);
                Button back = find(panel, Button.class, b -> "Back".contentEquals(b.getText()));
                assertNotNull(back);
                originalBack.set(back);
                originalRetry.set(retry);
                View decor = panel.getRootView();
                backOnly[0] = decor.getWidth() - panel.getWidth() + back.getWidth();
                backOnly[1] = decor.getHeight() - panel.getHeight() + back.getHeight();
                tiny[0] = decor.getWidth() - panel.getWidth() + retry.getWidth();
                tiny[1] = decor.getHeight() - panel.getHeight() + back.getHeight() - 1;
            });
            tabToReaderButton(window, "Back");
            window.onActivity(a -> {
                prior[0] = a.getWindow().getAttributes().width;
                prior[1] = a.getWindow().getAttributes().height;
            });
            try {
                window.onActivity(a -> a.getWindow().setLayout(backOnly[0], backOnly[1]));
                whenVisible(window, Button.class, b -> "Back".contentEquals(b.getText()) && !originalRetry.get().isShown(), back -> {
                    assertSame("hiding Retry replaced Back", originalBack.get(), back);
                    assertSame(back, back.getRootView().findFocus());
                    assertPdfActionName(back, "Back", "Back. Could not load page 1: Invalid PDF page.");
                    Button hidden = originalRetry.get();
                    assertTrue(hidden.isAttachedToWindow());
                    assertFalse(hidden.isEnabled());
                    AccessibilityNodeInfo node = hidden.createAccessibilityNodeInfo();
                    try { assertFalse(node.isVisibleToUser()); } finally { node.recycle(); }
                });
                window.onActivity(a -> a.getWindow().setLayout(prior[0], prior[1]));
                whenVisible(window, Button.class, b -> "Retry page 1".contentEquals(b.getText()) && b.isEnabled(), retry -> {
                    assertSame(originalRetry.get(), retry);
                    assertSame("restoring Retry moved keyboard focus", originalBack.get(), retry.getRootView().findFocus());
                });
                window.onActivity(a -> a.getWindow().setLayout(tiny[0], tiny[1]));
                whenVisible(window, android.widget.TextView.class, v -> "PDF error".contentEquals(v.getText())
                        && v.getGlobalVisibleRect(new Rect())
                        && find(v.getRootView(), Button.class, b -> "Back".contentEquals(b.getText())
                                && b.getGlobalVisibleRect(new Rect())) == null, v -> assertTrue(v.hasWindowFocus()));
                InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
            } finally { window.onActivity(a -> a.getWindow().setLayout(prior[0], prior[1])); }
            documentRow(window, row, v -> assertTrue(v.hasWindowFocus() && v.isShown()));
        }
    }

    /** Same preindexed divider and resizable Activity as the pager-focus case. */
    @Test public void collapsedPdfErrorKeepsReasonOnOneAccessibleAction() throws Exception {
        String row = InstrumentationRegistry.getArguments().getString("alldocLibrary.resizableDividerPdfRow");
        org.junit.Assume.assumeTrue("requires the prearranged two-page divider PDF", row != null);
        assertFalse(row.isEmpty());
        final String label = "Retry page 1", reason = "Could not load page 1: Invalid PDF page.";
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", tab -> assertTrue(tab.performClick()));
            documentRow(window, row, v -> assertTrue(v.hasWindowFocus() && v.performClick()));
            AtomicReference<android.widget.TextView> notice = new AtomicReference<>();
            AtomicReference<Button> focused = new AtomicReference<>();
            whenVisible(window, android.widget.TextView.class, v -> reason.contentEquals(v.getText()), notice::set);
            awaitServiceVisibleFailure(window, reason);
            tabToReaderButton(window, label);
            int[] prior = new int[2], singleRow = new int[2], shortWithNext = new int[2];
            window.onActivity(a -> {
                View root = a.findViewById(android.R.id.content);
                Button retry = find(root, Button.class, b -> label.contentEquals(b.getText()));
                assertNotNull(retry);
                assertSame(retry, root.findFocus());
                focused.set(retry);
                ViewGroup panel = compactRecoveryPanel(retry);
                Button back = find(panel, Button.class, b -> "Back".contentEquals(b.getText()));
                assertNotNull("requires the narrow compact error fixture", back);
                assertPdfActionName(retry, label, label);
                android.view.Window host = a.getWindow();
                prior[0] = host.getAttributes().width;
                prior[1] = host.getAttributes().height;
                int gap = (int) Math.ceil(8 * a.getResources().getDisplayMetrics().density);
                // A stacked Back and Retry, the short notice and one full pager target.
                float density = a.getResources().getDisplayMetrics().density;
                double font = Math.max(1.0, a.getResources().getConfiguration().fontScale);
                shortWithNext[0] = host.getDecorView().getWidth() - panel.getWidth() + retry.getWidth();
                shortWithNext[1] = host.getDecorView().getHeight() - panel.getHeight()
                        + 3 * (retry.getHeight() + gap) + (int) Math.ceil(20 * font * density);
                singleRow[0] = host.getDecorView().getWidth() - panel.getWidth()
                        + back.getWidth() + gap + retry.getWidth();
                singleRow[1] = host.getDecorView().getHeight() - panel.getHeight()
                        + Math.max(back.getHeight(), retry.getHeight());
            });
            try {
                window.onActivity(a -> a.getWindow().setLayout(singleRow[0], singleRow[1]));
                whenVisible(window, Button.class, b -> label.contentEquals(b.getText())
                        && android.text.TextUtils.equals(label + ". " + reason, b.getContentDescription()), retry -> {
                    assertSame("collapsing the notice replaced Retry", focused.get(), retry);
                    assertSame(retry, retry.getRootView().findFocus());
                    assertPdfActionName(retry, label, label + ". " + reason);
                    android.widget.TextView hidden = notice.get();
                    assertTrue(hidden.isAttachedToWindow());
                    assertFalse(hidden.isShown());
                    assertEquals(View.ACCESSIBILITY_LIVE_REGION_NONE, retry.getAccessibilityLiveRegion());
                    AccessibilityNodeInfo node = hidden.createAccessibilityNodeInfo();
                    try { assertFalse(node.isVisibleToUser()); } finally { node.recycle(); }
                    ViewGroup panel = compactRecoveryPanel(retry);
                    assertNull(find(panel, android.widget.TextView.class, v -> reason.contentEquals(v.getText())));
                    Button back = find(panel, Button.class, b -> "Back".contentEquals(b.getText()));
                    assertNotNull(back);
                    Rect backRect = new Rect(), retryRect = new Rect();
                    assertTrue(back.getGlobalVisibleRect(backRect) && retry.getGlobalVisibleRect(retryRect));
                    assertEquals(backRect.top, retryRect.top);
                    assertPdfActionName(back, "Back", "Back");
                });
            } finally { window.onActivity(a -> a.getWindow().setLayout(prior[0], prior[1])); }
            whenVisible(window, android.widget.TextView.class, v -> reason.contentEquals(v.getText()), v -> {
                Button retry = find(v.getRootView(), Button.class, b -> label.contentEquals(b.getText()));
                assertSame(notice.get(), v);
                assertSame("restoring the notice replaced Retry", focused.get(), retry);
                assertSame(retry, v.getRootView().findFocus());
                assertPdfActionName(retry, label, label);
            });
            awaitServiceVisibleFailure(window, reason);
            try {
                window.onActivity(a -> a.getWindow().setLayout(shortWithNext[0], shortWithNext[1]));
                whenVisible(window, Button.class, b -> label.contentEquals(b.getText())
                        && android.text.TextUtils.equals(label + ". " + reason, b.getContentDescription()), b -> {
                    assertSame(focused.get(), b);
                    assertSame(b, b.getRootView().findFocus());
                    assertPdfActionName(b, label, label + ". " + reason);
                    ViewGroup panel = compactRecoveryPanel(b);
                    assertNotNull(find(panel, android.widget.TextView.class, v -> "PDF error".contentEquals(v.getText())));
                    Button next = find(panel, Button.class, v -> "Next".contentEquals(v.getText()));
                    assertNotNull("short notice leaves room for Next", next);
                    assertTrue(next.isEnabled() && next.getHeight() >= b.getHeight());
                });
                activateReaderButtonFromKeyboard(window, "Next");
                whenVisible(window, ImageView.class, LibrarySearchInstrumentationTest::dividerFitsBody,
                        image -> assertTrue(image.isShown()));
            } finally { window.onActivity(a -> a.getWindow().setLayout(prior[0], prior[1])); }
            int[] side = new int[1];
            whenVisible(window, ImageView.class, v -> dividerFitsBody(v) && v.getWidth() >= 64,
                    image -> side[0] = image.getWidth());
            Bitmap expected = renderStockDivider(side[0]);
            try { assertDividerFrame(window, expected); } finally { expected.recycle(); }
        }
    }

    private static void assertPdfActionName(Button button, String caption, String name) {
        AccessibilityNodeInfo node = button.createAccessibilityNodeInfo();
        try {
            assertTrue(node.isVisibleToUser() && node.isEnabled() && node.isClickable() && node.isFocusable());
            assertEquals(caption, node.getText().toString());
            assertTrue("expected accessibility name: " + name, android.text.TextUtils.equals(name, node.getContentDescription()));
        } finally { node.recycle(); }
    }

    /** Owner-preindexed pdf-reader/quarter-point-divider.pdf in a narrow, resizable, original-colors window.
     * The first page is 0.25pt wide (zero at integral Android point precision); page 2 is blue over green.
     * This only resizes the launched Activity. It does not index files or change global settings. */
    @Test public void focusedRetrySurvivesPageNavigationCollapsingAndRestoring() throws Exception {
        String row = InstrumentationRegistry.getArguments().getString("alldocLibrary.resizableDividerPdfRow");
        org.junit.Assume.assumeTrue("requires the prearranged two-page divider PDF", row != null);
        assertFalse(row.isEmpty());
        final String label = "Retry page 1";
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", tab -> assertTrue(tab.performClick()));
            documentRow(window, row, v -> assertTrue(v.hasWindowFocus() && v.performClick()));
            whenVisible(window, android.widget.TextView.class,
                    v -> "Could not load page 1: Invalid PDF page.".contentEquals(v.getText()), v -> assertTrue(v.isShown()));
            tabToReaderButton(window, label);
            AtomicReference<Button> retry = new AtomicReference<>(), next = new AtomicReference<>();
            int[] prior = new int[2], shrinkTo = new int[1];
            window.onActivity(a -> {
                View content = a.findViewById(android.R.id.content);
                Button b = find(content, Button.class, v -> label.contentEquals(v.getText()));
                assertNotNull(b);
                assertSame(b, content.findFocus());
                retry.set(b);
                ViewGroup panel = compactRecoveryPanel(b);
                Button n = find(panel, Button.class, v -> "Next".contentEquals(v.getText()));
                assertNotNull("requires the compact error screen with Next initially visible", n);
                assertTrue(n.isEnabled());
                next.set(n);
                // Leave exactly enough content height for the primary controls and full notice.
                android.widget.TextView reason = find(panel, android.widget.TextView.class,
                        v -> "Could not load page 1: Invalid PDF page.".contentEquals(v.getText()));
                Button back = find(panel, Button.class, v -> "Back".contentEquals(v.getText()));
                assertNotNull(reason);
                assertNotNull(back);
                Rect notice = new Rect();
                reason.getDrawingRect(notice);
                panel.offsetDescendantRectToMyCoords(reason, notice);
                int end = Math.max(b.getBottom(), Math.max(notice.bottom, back.getBottom()));
                android.view.Window host = a.getWindow();
                prior[0] = host.getAttributes().width;
                prior[1] = host.getAttributes().height;
                int trim = panel.getHeight() - end;
                assertTrue("expected spare height containing the pager", trim >= n.getHeight());
                shrinkTo[0] = host.getDecorView().getHeight() - trim;
                assertTrue(shrinkTo[0] > 0);
            });
            try {
                window.onActivity(a -> a.getWindow().setLayout(prior[0], shrinkTo[0]));
                whenVisible(window, Button.class, b -> label.contentEquals(b.getText()) && b.hasWindowFocus()
                        && find(b.getRootView(), Button.class, v -> "Next".contentEquals(v.getText())) == null, b -> {
                    assertSame("Retry replaced when pager collapsed", retry.get(), b);
                    assertSame(b, b.getRootView().findFocus());
                    Button hidden = next.get();
                    assertTrue(hidden.isAttachedToWindow());
                    assertFalse(hidden.isShown() || hidden.isEnabled());
                    assertFalse(b.getRootView().getFocusables(View.FOCUS_FORWARD).contains(hidden));
                    AccessibilityNodeInfo focused = b.createAccessibilityNodeInfo();
                    AccessibilityNodeInfo dormant = hidden.createAccessibilityNodeInfo();
                    try {
                        assertTrue(focused.isFocused() && focused.isEnabled() && focused.isVisibleToUser());
                        assertEquals(label, focused.getText().toString());
                        assertFalse(dormant.isVisibleToUser());
                    } finally { dormant.recycle(); focused.recycle(); }
                });
            } finally { window.onActivity(a -> a.getWindow().setLayout(prior[0], prior[1])); }
            whenVisible(window, Button.class, b -> "Next".contentEquals(b.getText()) && b.isEnabled(), b -> {
                assertSame(next.get(), b);
                assertSame("restoring Next moved focus off Retry", retry.get(), b.getRootView().findFocus());
            });
            activateReaderButtonFromKeyboard(window, "Next");
            int[] side = new int[1];
            whenVisible(window, ImageView.class, LibrarySearchInstrumentationTest::dividerFitsBody,
                    image -> side[0] = image.getWidth());
            Bitmap expected = renderStockDivider(side[0]);
            try {
                assertDividerFrame(window, expected);
                activateReaderButtonFromKeyboard(window, "Previous");
                whenVisible(window, android.widget.TextView.class,
                        v -> "Could not load page 1: Invalid PDF page.".contentEquals(v.getText()), reason -> {
                            Button again = find(reason.getRootView(), Button.class, v -> label.contentEquals(v.getText()));
                            assertNotNull(again);
                            assertPdfActionName(again, label, label);
                            assertNull("compact page 1 failure still displays page 2", find(compactRecoveryPanel(again),
                                    ImageView.class, v -> v.getDrawable() instanceof android.graphics.drawable.BitmapDrawable));
                        });
                activateReaderButtonFromKeyboard(window, "Next");
                assertDividerFrame(window, expected);
            } finally { expected.recycle(); }
            activateReaderButtonFromKeyboard(window, "Back");
            documentRow(window, row, v -> assertTrue(v.hasWindowFocus()));
        }
    }

    private static void assertDividerFrame(ActivityScenario<Activity> window, Bitmap expected) throws Exception {
        int side = expected.getWidth();
        awaitPdfFrame(window, "PDF · Page 2 of 2", v -> dividerFitsBody(v) && v.getWidth() == side,
                bitmap -> {
                    OfficeGuidePixels.compareCrop(side, side, 0, 0, rows(expected), rows(bitmap));
                    return true;
                });
    }

    private static boolean dividerFitsBody(ImageView v) {
        if (!(v.getParent() instanceof ViewGroup) || !(v.getDrawable() instanceof android.graphics.drawable.BitmapDrawable)) {
            return false;
        }
        ViewGroup body = (ViewGroup) v.getParent();
        return OfficeGuidePixels.isCenteredSquareFit(body.getWidth(), body.getHeight(),
                v.getLeft(), v.getTop(), v.getWidth(), v.getHeight());
    }

    // Use the authored test asset, not the app's bitmap or a second provider grant.
    // PdfRenderer needs a seekable descriptor; an asset inside the test APK may be compressed.
    private static Bitmap renderStockDivider(int side) throws Exception {
        assertTrue("expected the compact divider fixture", side >= 64 && side <= 2048);
        Instrumentation test = InstrumentationRegistry.getInstrumentation();
        java.io.File copy = java.io.File.createTempFile("divider-reference-", ".pdf",
                test.getTargetContext().getCacheDir());
        try {
            try (java.io.DataInputStream in = new java.io.DataInputStream(test.getContext().getAssets()
                        .open("pdf-reader/quarter-point-divider.pdf"));
                    java.io.FileOutputStream out = new java.io.FileOutputStream(copy)) {
                byte[] bytes = new byte[695];
                in.readFully(bytes);
                assertEquals(-1, in.read());
                assertEquals("2bb0aee7669e499a7a9c47ef342043e7fd5e64ef162b4009eec73831814785ea",
                        String.format(java.util.Locale.ROOT, "%064x", new java.math.BigInteger(1,
                                java.security.MessageDigest.getInstance("SHA-256").digest(bytes))));
                out.write(bytes);
            }
            try (android.os.ParcelFileDescriptor fd = android.os.ParcelFileDescriptor.open(copy,
                        android.os.ParcelFileDescriptor.MODE_READ_ONLY);
                    android.graphics.pdf.PdfRenderer doc = new android.graphics.pdf.PdfRenderer(fd)) {
                assertEquals(2, doc.getPageCount());
                try (android.graphics.pdf.PdfRenderer.Page page = doc.openPage(1)) {
                    assertEquals(120, page.getWidth());
                    assertEquals(120, page.getHeight());
                    Bitmap expected = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888);
                    try {
                        expected.eraseColor(Color.WHITE);
                        android.graphics.Matrix fit = new android.graphics.Matrix();
                        fit.setScale((float) side / page.getWidth(), (float) side / page.getHeight());
                        page.render(expected, null, fit, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                        return expected;
                    } catch (RuntimeException | Error e) { expected.recycle(); throw e; }
                }
            }
        } finally { if (!copy.delete()) throw new java.io.IOException("could not retire divider reference"); }
    }

    private interface PixelCheck<T> { T check(Bitmap bitmap) throws Exception; }

    private static byte[] awaitOfficeGuidePage(ActivityScenario<Activity> window, int page, int banner) throws Exception {
        return awaitPdfFrame(window, "PDF · Page " + page + " of 3", LibrarySearchInstrumentationTest::guideFit, bitmap ->
                OfficeGuidePixels.fingerprint(bitmap.getWidth(), bitmap.getHeight(), banner, rows(bitmap)));
    }

    private static boolean guideFit(ImageView v) {
        return Math.abs(4L * v.getWidth() - 3L * v.getHeight()) <= 4;
    }

    private static boolean guideDetailFitsClip(ImageView image, int[] fit) {
        if (!(image.getParent() instanceof ViewGroup)) return false;
        ViewGroup clip = (ViewGroup) image.getParent();
        int w = Math.min(2 * fit[0], clip.getWidth()), h = Math.min(2 * fit[1], clip.getHeight());
        return image.getWidth() == w && image.getHeight() == h
                && image.getLeft() == (clip.getWidth() - w) / 2 && image.getTop() == (clip.getHeight() - h) / 2;
    }

    private static <T> T awaitPdfFrame(ActivityScenario<Activity> window, String heading, Predicate<ImageView> shape,
            PixelCheck<T> check) throws Exception {
        long deadline = SystemClock.uptimeMillis() + 5000;
        String last = "no complete page in the window";
        do {
            CompletableFuture<Bitmap> frame = new CompletableFuture<>();
            window.onActivity(a -> {
                View root = a.findViewById(android.R.id.content);
                ImageView image = find(root, ImageView.class, v -> v.isAttachedToWindow() && v.hasWindowFocus()
                        && v.getDrawable() instanceof android.graphics.drawable.BitmapDrawable && v.getWidth() >= 64
                        && shape.test(v));
                Rect clip = new Rect();
                if (image == null || find(root, android.widget.TextView.class, v -> heading.contentEquals(v.getText())) == null
                        || !image.getLocalVisibleRect(clip) || !clip.contains(0, 0, image.getWidth(), image.getHeight())) {
                    frame.complete(null);
                    return;
                }
                int[] origin = new int[2];
                image.getLocationInWindow(origin);
                clip.set(origin[0], origin[1], origin[0] + image.getWidth(), origin[1] + image.getHeight());
                Bitmap bitmap = Bitmap.createBitmap(clip.width(), clip.height(), Bitmap.Config.ARGB_8888);
                PixelCopy.request(a.getWindow(), clip, bitmap, status -> {
                    if (status == PixelCopy.SUCCESS && frame.complete(bitmap)) return;
                    bitmap.recycle();
                    if (status == PixelCopy.ERROR_SOURCE_NO_DATA) frame.complete(null);
                    else if (status != PixelCopy.SUCCESS)
                        frame.completeExceptionally(new AssertionError("PDF window PixelCopy status " + status));
                }, new android.os.Handler(a.getMainLooper()));
            });
            Bitmap bitmap;
            try { bitmap = frame.get(2, TimeUnit.SECONDS); }
            catch (java.util.concurrent.TimeoutException timeout) {
                // The UI callback may still be using the destination.
                frame.thenAccept(late -> { if (late != null) late.recycle(); });
                throw timeout;
            }
            if (bitmap != null) {
                try {
                    return check.check(bitmap);
                } catch (AssertionError staleFrame) {
                    last = staleFrame.getMessage();
                } finally { bitmap.recycle(); }
            }
            SystemClock.sleep(16);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError(heading + ": " + last);
    }

    /** Use only the owner's already-indexed, nonprivate malformed DOCX; no provider or catalog setup. */
    @Test public void systemBackFromAnOpenFailureRestoresTheSameLibraryWindow() {
        org.junit.Assume.assumeTrue("requires the system Back bridge", android.os.Build.VERSION.SDK_INT >= 33);
        checkReturnFromOpenFailure(window -> InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK));
    }

    @Test public void visibleBackFromAnOpenFailureIsKeyboardReachableAndRestoresLibrary() {
        checkReturnFromOpenFailure(window -> activateReaderButtonFromKeyboard(window, "Back to Home"));
    }

    /** Use the owner's existing RTL, short-wide window; never change device locale or window settings. */
    @Test public void leftArrowReachesBackOnTheRtlOpenFailureRow() {
        org.junit.Assume.assumeTrue("requires the arranged RTL paired-action window",
                "true".equals(InstrumentationRegistry.getArguments().getString("alldocLibrary.rtlFailurePair")));
        checkReturnFromOpenFailure(window -> {
            String choose = "Choose another document";
            String back = "Back to Home";
            tabToReaderButton(window, choose);
            button(window, choose, pick -> {
                assertTrue(pick.hasWindowFocus() && pick.hasFocus());
                assertEquals(View.LAYOUT_DIRECTION_RTL, pick.getRootView().getLayoutDirection());
                Button home = find(pick.getRootView(), Button.class, v -> back.contentEquals(v.getText()));
                assertNotNull(home);
                Rect start = new Rect(), end = new Rect();
                assertTrue(pick.getGlobalVisibleRect(start) && home.getGlobalVisibleRect(end));
                assertEquals(start.top, end.top);
                assertEquals(start.bottom, end.bottom);
                assertTrue("Back must be strictly to the left of Choose", end.right < start.left);
            });
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT);
            whenVisible(window, Button.class, b -> back.contentEquals(b.getText()) && b.hasFocus(),
                    focused -> assertTrue(focused.isEnabled() && focused.hasWindowFocus()));
            activateReaderButtonFromKeyboard(window, back);
        });
    }

    private static final String MALFORMED_REASON = "Missing ZIP end record";

    private static android.widget.TextView assertPoliteOpenFailureReason(View root) {
        android.widget.TextView reason = find(root, android.widget.TextView.class, v -> MALFORMED_REASON.contentEquals(v.getText()));
        assertNotNull(reason);
        assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, reason.getAccessibilityLiveRegion());
        AccessibilityNodeInfo node = reason.createAccessibilityNodeInfo();
        try {
            assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, node.getLiveRegion());
            assertEquals(MALFORMED_REASON, String.valueOf(node.getText()));
            assertTrue(node.isVisibleToUser());
            assertFalse(node.isClickable());
        } finally { node.recycle(); }
        return reason;
    }

    // Query the service-visible tree, not a node synthesized directly by a View. Never
    // request accessibility focus or act on a node; the fixture owner checks speech separately.
    private static boolean hasPoliteFailure(AccessibilityNodeInfo root, String pkg, int windowId, String reason) {
        if (root == null || root.getWindowId() != windowId ||
                !android.text.TextUtils.equals(pkg, root.getPackageName())) return false;
        List<AccessibilityNodeInfo> matches = root.findAccessibilityNodeInfosByText(reason);
        try {
            int visible = 0;
            for (AccessibilityNodeInfo node : matches) {
                if (!node.isVisibleToUser() || !android.text.TextUtils.equals(reason, node.getText())) continue;
                if (node.getWindowId() != windowId || !android.text.TextUtils.equals(pkg, node.getPackageName())
                        || !node.isImportantForAccessibility() || node.isClickable()
                        || node.getLiveRegion() != View.ACCESSIBILITY_LIVE_REGION_POLITE) return false;
                visible++;
            }
            return visible == 1;
        } finally {
            for (AccessibilityNodeInfo node : matches) node.recycle();
        }
    }

    private static void awaitServiceVisibleFailure(ActivityScenario<Activity> window, String reason) {
        Instrumentation runner = InstrumentationRegistry.getInstrumentation();
        String pkg = runner.getTargetContext().getPackageName();
        UiAutomation observer = observingAutomation(runner);
        AtomicInteger windowId = new AtomicInteger(-1);
        long deadline = SystemClock.uptimeMillis() + 5000;
        do {
            // An Activity launched before accessibility connected may not have a window id yet.
            if (windowId.get() < 0) window.onActivity(a -> {
                AccessibilityNodeInfo decor = a.getWindow().getDecorView().createAccessibilityNodeInfo();
                try { windowId.set(decor.getWindowId()); }
                finally { decor.recycle(); }
            });
            AccessibilityNodeInfo root = observer.getRootInActiveWindow();
            try {
                if (windowId.get() >= 0 && hasPoliteFailure(root, pkg, windowId.get(), reason)) return;
            } finally {
                if (root != null) root.recycle();
            }
            SystemClock.sleep(16);
        } while (SystemClock.uptimeMillis() < deadline);
        fail("expected one visible polite failure reason in the app's accessibility window: " + reason);
    }

    /** Verify the arranged tall window without changing font scale, size, locale or provider state. */
    @Test public void roomyOpenFailureShowsTitleReasonAndKeyboardBack() {
        org.junit.Assume.assumeTrue("requires the arranged tall open-failure window",
                "true".equals(InstrumentationRegistry.getArguments().getString("alldocLibrary.roomyFailure")));
        checkReturnFromOpenFailure(window -> {
            String heading = "Couldn’t open document";
            whenVisible(window, android.widget.TextView.class, v -> v.hasWindowFocus() && heading.contentEquals(v.getText()), title -> {
                View root = title.getRootView();
                android.widget.TextView reason = assertPoliteOpenFailureReason(root);
                assertEquals(View.ACCESSIBILITY_LIVE_REGION_NONE, title.getAccessibilityLiveRegion());
                AccessibilityNodeInfo node = title.createAccessibilityNodeInfo();
                try {
                    assertEquals(heading, String.valueOf(node.getText()));
                    assertTrue(node.isVisibleToUser() && node.isEnabled());
                } finally { node.recycle(); }
                Rect area = new Rect(), top = new Rect(), body = new Rect();
                assertTrue(root.getGlobalVisibleRect(area) && title.getGlobalVisibleRect(top) && reason.getGlobalVisibleRect(body));
                assertTrue("title and reason in lower content area", top.top >= area.centerY() && top.bottom <= body.top);
                for (String label : new String[]{"Choose another document", "Back to Home"}) {
                    Button b = find(root, Button.class, v -> label.contentEquals(v.getText()));
                    Rect hit = new Rect();
                    assertNotNull(b);
                    assertEquals(label, View.ACCESSIBILITY_LIVE_REGION_NONE, b.getAccessibilityLiveRegion());
                    assertTrue(label, b.isEnabled() && b.getGlobalVisibleRect(hit) && body.bottom <= hit.top && area.contains(hit));
                }
            });
            awaitServiceVisibleFailure(window, MALFORMED_REASON);
            activateReaderButtonFromKeyboard(window, "Back to Home");
        });
    }

    /** Only resize the launched test Activity, in the fixture owner's existing resizable window. */
    @Test public void keyboardBackStaysFocusedWhenTheOpenErrorTitleCollapses() {
        org.junit.Assume.assumeTrue("requires a tall, resizable error fixture",
                "true".equals(InstrumentationRegistry.getArguments().getString("alldocLibrary.resizableFailure")));
        checkReturnFromOpenFailure(window -> {
            String heading = "Couldn’t open document", back = "Back to Home";
            whenVisible(window, android.widget.TextView.class,
                    v -> v.hasWindowFocus() && heading.contentEquals(v.getText()), v -> assertTrue(v.isShown()));
            tabToReaderButton(window, back);
            AtomicReference<Button> focused = new AtomicReference<>();
            AtomicReference<android.widget.TextView> reason = new AtomicReference<>();
            button(window, back, b -> {
                assertTrue(b.hasFocus());
                focused.set(b);
                reason.set(assertPoliteOpenFailureReason(b.getRootView()));
            });
            int[] prior = new int[3];
            window.onActivity(a -> {
                android.view.Window w = a.getWindow();
                prior[0] = w.getAttributes().width;
                prior[1] = w.getAttributes().height;
                prior[2] = w.getDecorView().getHeight();
            });
            try {
                window.onActivity(a -> a.getWindow().setLayout(prior[0],
                        Math.round(128 * a.getResources().getDisplayMetrics().density)));
                whenVisible(window, Button.class, b -> back.contentEquals(b.getText()) && b.hasWindowFocus()
                        && b.getRootView().getHeight() < prior[2]
                        && find(b.getRootView(), android.widget.TextView.class, v -> heading.contentEquals(v.getText())) == null, b -> {
                    assertSame("compact layout replaced the focused Back", focused.get(), b);
                    assertSame(reason.get(), assertPoliteOpenFailureReason(b.getRootView()));
                    assertSame(b, b.getRootView().findFocus());
                    AccessibilityNodeInfo node = b.createAccessibilityNodeInfo();
                    try { assertTrue(node.isVisibleToUser() && node.isEnabled() && node.isFocused()); }
                    finally { node.recycle(); }
                });
            } finally { window.onActivity(a -> a.getWindow().setLayout(prior[0], prior[1])); }
            whenVisible(window, android.widget.TextView.class, v -> v.hasWindowFocus() && heading.contentEquals(v.getText())
                    && v.getRootView().getHeight() == prior[2], title -> {
                Button b = find(title.getRootView(), Button.class, v -> back.contentEquals(v.getText()));
                assertSame("restoring the title replaced the focused Back", focused.get(), b);
                assertSame(reason.get(), assertPoliteOpenFailureReason(b.getRootView()));
                assertSame(b, title.getRootView().findFocus());
            });
            // Do not tab to Back again: Enter must activate uninterrupted focus.
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER);
        });
    }

    private static void checkReturnFromOpenFailure(java.util.function.Consumer<ActivityScenario<Activity>> leaveFailure) {
        String label = InstrumentationRegistry.getArguments().getString("alldocLibrary.malformedRowCaption");
        org.junit.Assume.assumeTrue("requires the uniquely named, already-indexed malformed fixture", label != null);
        assertFalse(label.isEmpty());
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", tab -> assertTrue(tab.performClick()));
            AtomicReference<Activity> original = new AtomicReference<>();
            window.onActivity(original::set);
            documentRow(window, label, row -> assertTrue(row.hasWindowFocus() && row.performClick()));
            whenVisible(window, android.widget.TextView.class, v -> v.hasWindowFocus() &&
                    MALFORMED_REASON.contentEquals(v.getText()), v ->
                    assertNull(find(v.getRootView(), EditText.class, e -> "Find documents".equals(e.getContentDescription()))));
            leaveFailure.accept(window);
            whenVisible(window, EditText.class, e -> e.hasWindowFocus() && "Find documents".equals(e.getContentDescription()),
                    restored -> assertFalse(restored.hasFocus()));
            documentRow(window, label, row -> assertTrue(row.isShown()));
            window.onActivity(activity -> assertSame(original.get(), activity));
        }
    }

    @Test public void enteringLibraryShowsIdleFieldWithoutOpeningKeyboard() {
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", tab -> assertTrue(tab.performClick()));
            AtomicReference<EditText> field = new AtomicReference<>();
            AtomicReference<Editable> buffer = new AtomicReference<>();
            whenVisible(window, EditText.class, e -> e.hasWindowFocus() && e.isLaidOut()
                    && "Find documents".equals(e.getContentDescription()), e -> {
                assertFalse("section entry must not focus the editor", e.hasFocus());
                AccessibilityNodeInfo node = e.createAccessibilityNodeInfo();
                try {
                    assertEquals("Find documents", String.valueOf(node.getContentDescription()));
                    assertTrue("idle field must remain editable and reachable",
                            node.isEditable() && node.isFocusable() && node.isEnabled() && !node.isFocused());
                    assertTrue("idle field must accept accessible text entry", node.getActionList()
                            .contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_TEXT));
                } finally {
                    node.recycle();
                }
                assertNull(find(e.getRootView(), Button.class, b -> "Close search".contentEquals(b.getText())));
                if (android.os.Build.VERSION.SDK_INT >= 30) assertTrue(imeSettled(e, false));
                field.set(e);
                buffer.set(e.getText());
            });
            activateIdleSearch(window);
            button(window, "Close search", close -> {
                assertSame(field.get(), close.getRootView().findFocus());
                assertSame(buffer.get(), field.get().getText());
            });
        }
    }

    @Test public void libraryQueryKeepsTheComposingEditorAcrossResultPresentation() {
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", b -> assertTrue(b.performClick()));
            activateIdleSearch(window);
            AtomicReference<EditText> live = new AtomicReference<>();
            AtomicReference<Editable> buffer = new AtomicReference<>();
            AtomicReference<InputConnection> connection = new AtomicReference<>();
            whenVisible(window, EditText.class,
                    e -> e.hasFocus() && "Find documents".equals(e.getContentDescription()), editor -> {
                live.set(editor);
                buffer.set(editor.getText());
                InputConnection input = editor.onCreateInputConnection(new EditorInfo());
                assertNotNull(input);
                connection.set(input);
                assertTrue(input.setComposingText("report", 1));
                assertTrue(input.setSelection(1, 4));
            });
            // Clear is published by Shell only after the original registration takes the query.
            EditText editor = live.get();
            button(window, "Clear search", clear -> {
                assertTrue(editor.isAttachedToWindow() && editor.hasFocus());
                assertSame(buffer.get(), editor.getText());
                assertEquals("report", editor.getText().toString());
                assertEquals(1, editor.getSelectionStart());
                assertEquals(4, editor.getSelectionEnd());
                assertEquals(0, BaseInputConnection.getComposingSpanStart(buffer.get()));
                assertEquals(6, BaseInputConnection.getComposingSpanEnd(buffer.get()));
                assertTrue(connection.get().finishComposingText());
                assertTrue(clear.performClick());
            });
            button(window, "Close search", close -> {
                assertTrue(editor.isAttachedToWindow() && editor.hasFocus());
                assertEquals(0, editor.length());
                assertEquals(-1, BaseInputConnection.getComposingSpanStart(editor.getText()));
                assertTrue(close.performClick());
            });
            awaitIdleEmptyField(window, editor, buffer.get());
            activateIdleSearch(window);
            // The registered result pump runs after this dispatch. Escape must retain the
            // preceding edit even when the query's ordinary notification is still pending.
            whenVisible(window, EditText.class, e -> e.hasFocus() && "Find documents".equals(e.getContentDescription()), e -> {
                live.set(e);
                InputConnection input = e.onCreateInputConnection(new EditorInfo());
                assertNotNull(input);
                assertTrue(input.commitText("new query", 1));
                assertTrue(input.setSelection(6, 2));
                buffer.set(e.getText());
                assertTrue(e.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE)));
                assertFalse("Escape must release the live editor immediately", e.hasFocus());
            });
            whenVisible(window, Button.class, b -> isTrailingClear(b, live.get()), clear -> {
                EditText e = live.get();
                assertSame(e, find(clear.getRootView(), EditText.class, v -> "Find documents".equals(v.getContentDescription())));
                assertSame(buffer.get(), e.getText());
                assertEquals("new query", e.getText().toString());
                assertEquals(6, e.getSelectionStart());
                assertEquals(2, e.getSelectionEnd());
                assertFalse(e.hasFocus());
            });
        }
    }

    @Test public void typingAndSwitchingTabsInOneDispatchKeepsBothInputs() {
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", b -> assertTrue(b.performClick()));
            activateIdleSearch(window);
            whenVisible(window, EditText.class, e -> e.hasFocus() && "Find documents".equals(e.getContentDescription()), e -> {
                Button recents = find(e.getRootView(), Button.class, b -> "Recents".contentEquals(b.getText()));
                assertNotNull(recents);
                InputConnection input = e.onCreateInputConnection(new EditorInfo());
                assertNotNull(input);
                assertTrue(input.commitText("tab query", 1));
                assertTrue(input.setSelection(1, 6));
                assertTrue(recents.performClick());
            });
            button(window, "Recents (selected)", b -> assertNull(find(b.getRootView(), EditText.class,
                    e -> "Find documents".equals(e.getContentDescription()))));
            button(window, "Library", b -> assertTrue(b.performClick()));
            whenVisible(window, EditText.class, e -> e.hasWindowFocus() && "tab query".contentEquals(e.getText()), e -> {
                assertFalse(e.hasFocus());
                assertEquals(1, e.getSelectionStart());
                assertEquals(6, e.getSelectionEnd());
                assertTrue(e.requestFocusFromTouch());
            });
            whenVisible(window, EditText.class, e -> e.hasFocus() && "Find documents".equals(e.getContentDescription()), e -> {
                assertEquals("tab query", e.getText().toString());
                assertEquals(1, e.getSelectionStart());
                assertEquals(6, e.getSelectionEnd());
                assertEquals(-1, BaseInputConnection.getComposingSpanStart(e.getText()));
            });
        }
    }

    /** Requires distinct accessible row names on the first two pages of a stable, preloaded fixture. */
    @Test public void confirmingCurrentSortStaysOnTheSecondLibraryPage() {
        String first = InstrumentationRegistry.getArguments().getString("alldocLibrary.sortFirstRow");
        String second = InstrumentationRegistry.getArguments().getString("alldocLibrary.sortSecondRow");
        org.junit.Assume.assumeTrue("requires the two-page Library fixture", first != null && second != null);
        assertFalse(first.isEmpty() || second.isEmpty() || first.equals(second));
        try (ActivityScenario<Activity> window = launchHome()) {
            whenVisible(window, View.class, v -> LibraryPagingInstrumentationTest.homeTab(v, "Library", false),
                    tab -> assertTrue(tab.performClick()));
            awaitSortPage(window, first, second, false);
            button(window, "Next results", next -> assertTrue(next.performClick()));
            awaitSortPage(window, second, first, true);
            button(window, "Sort documents · Recently modified", sort -> assertTrue(sort.performClick()));
            button(window, "Recently modified (selected)", choice -> assertTrue(choice.performClick()));
            awaitSortPage(window, second, first, true);
        }
    }

    private static void awaitSortPage(ActivityScenario<Activity> window, String present, String absent, boolean later) {
        whenVisible(window, View.class, row -> row.isEnabled() && row.isClickable()
                && android.text.TextUtils.equals(present, row.getContentDescription()), row -> {
            View root = row.getRootView();
            assertNull(find(root, View.class, other -> other.isClickable()
                    && android.text.TextUtils.equals(absent, other.getContentDescription())));
            assertEquals(later, find(root, Button.class, b -> "Previous results".contentEquals(b.getText())) != null);
            assertNotNull(find(root, Button.class, b -> "Sort documents · Recently modified".contentEquals(b.getText())));
        });
    }

    @Test public void endKeyMovesDockFocusWithoutSelectingFolders() {
        try (ActivityScenario<Activity> window = launchHome()) {
            whenVisible(window, View.class, v -> LibraryPagingInstrumentationTest.homeTab(v, "Library", false),
                    tab -> assertTrue(tab.performClick()));
            whenVisible(window, View.class, v -> v.hasWindowFocus()
                    && LibraryPagingInstrumentationTest.homeTab(v, "Library", true),
                    tab -> assertTrue(tab.requestFocusFromTouch()));
            window.onActivity(activity -> {
                View focused = activity.getCurrentFocus();
                assertNotNull(focused);
                assertTrue(focused.hasWindowFocus() && LibraryPagingInstrumentationTest.homeTab(focused, "Library", true));
                // Dispatch through this Activity's window, not directly to a choice's key listener.
                long down = SystemClock.uptimeMillis();
                assertTrue(activity.dispatchKeyEvent(new KeyEvent(down, down, KeyEvent.ACTION_DOWN,
                        KeyEvent.KEYCODE_MOVE_END, 0)));
                assertTrue(activity.dispatchKeyEvent(new KeyEvent(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP,
                        KeyEvent.KEYCODE_MOVE_END, 0)));
            });
            whenVisible(window, View.class, v -> v.hasWindowFocus() && v.isFocused()
                    && LibraryPagingInstrumentationTest.homeTab(v, "Folders", false), folders -> {
                View root = folders.getRootView();
                assertNotNull("Library must still be selected", find(root, View.class,
                        v -> LibraryPagingInstrumentationTest.homeTab(v, "Library", true)));
                assertNotNull("Library field must stay mounted", find(root, EditText.class,
                        e -> "Find documents".equals(e.getContentDescription())));
            });
        }
    }

    @Test public void reselectingLibraryKeepsTheQueryButReleasesEditorFocus() {
        boolean verifyIme = "true".equals(InstrumentationRegistry.getArguments()
                .getString("alldocLibrary.requireDockedIme"));
        if (verifyIme) assertTrue("docked IME qualification requires API 30+", android.os.Build.VERSION.SDK_INT >= 30);
        try (ActivityScenario<Activity> window = launchHome()) {
            whenVisible(window, View.class, v -> LibraryPagingInstrumentationTest.homeTab(v, "Library", false),
                    tab -> assertTrue(tab.performClick()));
            activateIdleSearch(window);
            AtomicReference<EditText> field = new AtomicReference<>();
            AtomicReference<Editable> buffer = new AtomicReference<>();
            whenVisible(window, View.class, tab -> LibraryPagingInstrumentationTest.homeTab(tab, "Library", true)
                    && (!verifyIme || imeSettled(tab, true))
                    && find(tab.getRootView(), EditText.class, EditText::hasFocus) != null, tab -> {
                EditText editor = find(tab.getRootView(), EditText.class, EditText::hasFocus);
                assertEquals("Find documents", editor.getContentDescription());
                InputConnection connection = editor.onCreateInputConnection(new EditorInfo());
                assertNotNull(connection);
                assertTrue(connection.commitText("report", 1));
                editor.setSelection(5, 2);
                field.set(editor);
                buffer.set(editor.getText());
                assertTrue(tab.performClick());
            });
            whenVisible(window, Button.class, clear -> "Clear search".contentEquals(clear.getText())
                    && !field.get().hasFocus() && (!verifyIme || imeSettled(clear, false)), clear -> {
                EditText editor = find(clear.getRootView(), EditText.class, e -> e == field.get());
                assertNotNull("the same search field must remain mounted", editor);
                assertSame(buffer.get(), editor.getText());
                assertEquals("report", editor.getText().toString());
                assertEquals(5, editor.getSelectionStart());
                assertEquals(2, editor.getSelectionEnd());
            });
        }
    }

    @Test public void pendingEditKeepsTheSortMenuAndTheSameField() {
        boolean verifyIme = "true".equals(InstrumentationRegistry.getArguments()
                .getString("alldocLibrary.requireDockedIme"));
        if (verifyIme) assertTrue("docked IME qualification requires API 30+", android.os.Build.VERSION.SDK_INT >= 30);
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", b -> assertTrue(b.performClick()));
            activateIdleSearch(window);
            AtomicReference<EditText> field = new AtomicReference<>();
            AtomicReference<Editable> buffer = new AtomicReference<>();
            whenVisible(window, Button.class, b -> b.isEnabled() && b.getText().toString().startsWith("Sort documents · ")
                    && (!verifyIme || imeSettled(b, true)) && find(b.getRootView(), EditText.class, EditText::hasFocus) != null, sort -> {
                EditText editor = find(sort.getRootView(), EditText.class, EditText::hasFocus);
                assertEquals("Find documents", editor.getContentDescription());
                field.set(editor);
                InputConnection connection = editor.onCreateInputConnection(new EditorInfo());
                assertNotNull(connection);
                assertTrue(connection.commitText("edited", 1));
                editor.setSelection(5, 2);
                buffer.set(editor.getText());
                assertTrue(sort.performClick());
            });
            whenVisible(window, Button.class, b -> "Name A–Z".contentEquals(b.getText())
                    && (!verifyIme || imeSettled(b, false)), choice -> {
                EditText editor = field.get();
                assertSame(buffer.get(), editor.getText());
                assertEquals(5, editor.getSelectionStart());
                assertEquals(2, editor.getSelectionEnd());
                assertFalse("opening Sort should release the retained editor", editor.hasFocus());
                assertTrue(choice.performClick());
            });
            button(window, "Sort documents · Name A–Z", sort -> {
                EditText current = find(sort.getRootView(), EditText.class,
                        e -> "Find documents".equals(e.getContentDescription()));
                assertSame(field.get(), current);
                assertEquals("edited", current.getText().toString());
            });
        }
    }

    @Test public void typingBeforeTrailingClickKeepsTheNewEditAndSelection() {
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", b -> assertTrue(b.performClick()));
            activateIdleSearch(window);
            AtomicReference<EditText> field = new AtomicReference<>();
            AtomicReference<Editable> buffer = new AtomicReference<>();
            button(window, "Close search", oldClose -> {
                EditText e = find(oldClose.getRootView(), EditText.class, EditText::hasFocus);
                assertNotNull(e);
                assertEquals("Find documents", e.getContentDescription());
                field.set(e);
                buffer.set(e.getText());
                assertTrue(e.onCreateInputConnection(new EditorInfo()).commitText("report", 1));
                assertTrue(oldClose.performClick());
            });
            EditText editor = field.get();
            whenVisible(window, Button.class, b -> isTrailingClear(b, editor), oldClear -> {
                assertSame(buffer.get(), editor.getText());
                assertTrue(editor.hasFocus());
                assertEquals("report", editor.getText().toString());
                InputConnection input = editor.onCreateInputConnection(new EditorInfo());
                assertTrue(input.commitText("s", 1));
                assertTrue(input.deleteSurroundingText(1, 0)); // same bytes, different edit
                editor.setSelection(5, 2);
                assertTrue(oldClear.performClick());
            });
            // A later section action gives a visible acknowledgement past the queued click.
            whenVisible(window, Button.class, b -> b.isEnabled() && b.getText().toString().startsWith("Sort documents · "),
                    sort -> assertTrue(sort.performClick()));
            button(window, "Done sorting", done -> {
                assertTrue(editor.isAttachedToWindow());
                assertSame(buffer.get(), editor.getText());
                assertEquals("report", editor.getText().toString());
                assertEquals(5, editor.getSelectionStart());
                assertEquals(2, editor.getSelectionEnd());
                assertTrue(done.performClick());
            });
            whenVisible(window, Button.class, b -> isTrailingClear(b, editor), clear -> assertTrue(clear.performClick()));
            button(window, "Close search", close -> {
                assertEquals(0, editor.length());
                assertSame(buffer.get(), editor.getText());
                assertTrue(close.performClick());
            });
            awaitIdleEmptyField(window, editor, buffer.get());
        }
    }

    private static void awaitIdleEmptyField(ActivityScenario<Activity> window, EditText editor, Editable buffer) {
        whenVisible(window, EditText.class, e -> e == editor && !e.hasFocus() && e.hasWindowFocus()
                && find(e.getRootView(), Button.class, b -> "Close search".contentEquals(b.getText())) == null, e -> {
            assertSame(buffer, e.getText());
            assertEquals(0, e.length());
        });
    }

    @Test public void clearFromBeforeEscapeCannotEraseARefocusedQueryInTheSameDispatch() {
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", tab -> assertTrue(tab.performClick()));
            activateIdleSearch(window);
            AtomicReference<EditText> field = new AtomicReference<>();
            AtomicReference<Editable> buffer = new AtomicReference<>();
            button(window, "Close search", close -> {
                EditText e = find(close.getRootView(), EditText.class, EditText::hasFocus);
                assertNotNull(e);
                field.set(e);
                buffer.set(e.getText());
                InputConnection input = e.onCreateInputConnection(new EditorInfo());
                assertNotNull(input);
                assertTrue(input.commitText("report", 1));
                assertTrue(input.setSelection(5, 2));
            });
            whenVisible(window, Button.class, b -> isTrailingClear(b, field.get()), old -> {
                EditText e = field.get();
                assertTrue(e.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE)));
                assertFalse(e.hasFocus());
                assertTrue(e.requestFocusFromTouch());
                assertTrue(old.performClick());
            });
            // A fresh section action acknowledges the earlier queued click; do not infer
            // rejection from an assertion in the same dispatch as the held Clear.
            whenVisible(window, Button.class, b -> b.isEnabled() && b.getText().toString().startsWith("Sort documents · "),
                    sort -> assertTrue(sort.performClick()));
            button(window, "Done sorting", done -> {
                EditText e = field.get();
                assertTrue(e.isAttachedToWindow());
                assertSame(buffer.get(), e.getText());
                assertEquals("report", e.getText().toString());
                assertEquals(5, e.getSelectionStart());
                assertEquals(2, e.getSelectionEnd());
                assertTrue(done.performClick());
            });
        }
    }

    // A No-matches card also says Clear search; only the header shares the editor's row.
    private static boolean isTrailingClear(Button button, EditText editor) {
        android.graphics.Rect a = new android.graphics.Rect(), b = new android.graphics.Rect();
        return "Clear search".contentEquals(button.getText()) && button.getGlobalVisibleRect(a)
                && editor.getGlobalVisibleRect(b) && a.top < b.bottom && b.top < a.bottom;
    }

    /** A Find tap waiting for layout must not open the editor after a trip to another window. */
    @Test public void returningFromDialogDoesNotReplayPendingFind() {
        String slot = InstrumentationRegistry.getArguments().getString("alldocLibrary.searchSlot");
        org.junit.Assume.assumeTrue("requires a visible inline or wrapped Find action",
                "wide".equals(slot) || "compact".equals(slot));
        org.junit.Assume.assumeTrue("requires observable docked IME and suppressLayout",
                android.os.Build.VERSION.SDK_INT >= 30 && "true".equals(InstrumentationRegistry.getArguments()
                        .getString("alldocLibrary.requireDockedIme")));
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", tab -> assertTrue(tab.performClick()));
            AtomicReference<EditText> field = new AtomicReference<>();
            AtomicReference<Editable> buffer = new AtomicReference<>();
            AtomicReference<View> launcher = new AtomicReference<>();
            whenVisible(window, EditText.class, e -> e.isLaidOut() && imeSettled(e, false)
                    && "Find documents".equals(e.getContentDescription()), e -> {
                field.set(e);
                buffer.set(e.getText());
                View find = find((View) e.getParent(), View.class, v -> v != e && v.isEnabled()
                        && v.isClickable() && "Find documents".equals(v.getContentDescription()));
                assertNotNull("fixture must expose Find", find);
                assertTrue(find.requestFocusFromTouch());
                launcher.set(find);
            });
            EditText editor = field.get();
            AtomicReference<android.app.Dialog> dialog = new AtomicReference<>();
            AtomicReference<ViewGroup> held = new AtomicReference<>();
            AtomicBoolean laidOut = new AtomicBoolean();
            View.OnLayoutChangeListener layout = (v, l, t, r, b, ol, ot, or, ob) -> laidOut.set(true);
            try {
                window.onActivity(activity -> {
                    ViewGroup parent = (ViewGroup) editor.getParent();
                    assertFalse(parent.isLayoutSuppressed());
                    parent.suppressLayout(true);
                    held.set(parent);
                    editor.addOnLayoutChangeListener(layout);
                    editor.requestLayout();
                    assertSame(launcher.get(), activity.getCurrentFocus());
                    assertTrue(launcher.get().performClick());
                    assertTrue(editor.isLayoutRequested() && !editor.hasFocus());
                    android.app.Dialog other = new android.app.Dialog(activity);
                    dialog.set(other);
                    Button content = new Button(activity);
                    content.setText("Dismiss");
                    other.setContentView(content);
                    other.show();
                });
                whenVisible(window, EditText.class, e -> e == editor && !e.hasWindowFocus()
                        && dialog.get().getWindow().getDecorView().hasWindowFocus(), e -> {
                    assertFalse(laidOut.get());
                    dialog.get().dismiss();
                });
                whenVisible(window, EditText.class, e -> e == editor && e.hasWindowFocus(), e -> {
                    assertSame("must return to the pre-click target", launcher.get(), e.getRootView().findFocus());
                    assertFalse(laidOut.get());
                    held.get().suppressLayout(false);
                    held.set(null);
                    e.requestLayout();
                });
                whenVisible(window, EditText.class, e -> e == editor && laidOut.get(), e -> {
                    assertSame(buffer.get(), e.getText());
                    assertSame("stale tap stole focus", launcher.get(), e.getRootView().findFocus());
                    assertTrue(imeSettled(e, false));
                    assertNull(find(e.getRootView(), Button.class, b -> "Close search".contentEquals(b.getText())));
                    assertTrue("a fresh Find must still work", launcher.get().performClick());
                });
                whenVisible(window, EditText.class, e -> e == editor && e.hasFocus() && imeSettled(e, true),
                        e -> assertSame(buffer.get(), e.getText()));
            } finally {
                window.onActivity(activity -> {
                    if (dialog.get() != null && dialog.get().isShowing()) dialog.get().dismiss();
                    editor.removeOnLayoutChangeListener(layout);
                    if (held.get() != null) held.get().suppressLayout(false);
                });
            }
        }
    }

    /** Clear requests focus after layout. A newer IME Search must cancel that request too. */
    @Test public void submittingBeforeClearLayoutDoesNotReopenTheDockedIme() {
        org.junit.Assume.assumeTrue("requires the docked-IME fixture", "true".equals(
                InstrumentationRegistry.getArguments().getString("alldocLibrary.requireDockedIme")));
        assertTrue("requires observable IME insets", android.os.Build.VERSION.SDK_INT >= 30);
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", b -> assertTrue(b.performClick()));
            activateIdleSearch(window);
            AtomicReference<EditText> field = new AtomicReference<>();
            AtomicReference<Editable> buffer = new AtomicReference<>();
            AtomicReference<ViewGroup> held = new AtomicReference<>();
            AtomicBoolean laidOut = new AtomicBoolean();
            View.OnLayoutChangeListener observed = (v, l, t, r, b, ol, ot, or, ob) -> laidOut.set(true);
            whenVisible(window, EditText.class, e -> e.hasFocus() && imeSettled(e, true)
                    && "Find documents".equals(e.getContentDescription()), e -> {
                field.set(e);
                buffer.set(e.getText());
                assertTrue(e.onCreateInputConnection(new EditorInfo()).commitText("before", 1));
            });
            EditText editor = field.get();
            try {
                button(window, "Clear search", clear -> {
                    // Hold only this editor's layout, not the Activity, result pump or IME insets.
                    ViewGroup parent = (ViewGroup) editor.getParent();
                    assertFalse(parent.isLayoutSuppressed());
                    held.set(parent);
                    parent.suppressLayout(true);
                    editor.addOnLayoutChangeListener(observed);
                    editor.requestLayout();
                    assertTrue(clear.performClick());
                });
                whenVisible(window, EditText.class, e -> e == editor && e.length() == 0, e -> {
                    assertTrue(e.hasFocus() && e.isLayoutRequested() && !laidOut.get());
                    InputMethodManager ime = e.getContext().getSystemService(InputMethodManager.class);
                    assertTrue(ime.isActive(e) && imeSettled(e, true));
                    assertTrue(e.onCreateInputConnection(new EditorInfo()).commitText("report", 1));
                    e.setSelection(5, 2);
                    e.onEditorAction(EditorInfo.IME_ACTION_SEARCH);
                });
                whenVisible(window, EditText.class, e -> e == editor && imeSettled(e, false), e -> {
                    assertFalse("deferred focus must still be waiting", laidOut.get());
                    held.get().suppressLayout(false);
                    held.set(null);
                    e.requestLayout();
                });
                whenVisible(window, EditText.class, e -> e == editor && laidOut.get(), e -> assertTrue(e.hasFocus()));
                // Sample past the posted show and ensuing platform animation, not just at layout return.
                long until = SystemClock.uptimeMillis() + 1000;
                do {
                    window.onActivity(activity -> {
                        assertTrue(editor.isAttachedToWindow() && editor.hasFocus() && imeSettled(editor, false));
                        assertSame(buffer.get(), editor.getText());
                        assertEquals("report", editor.getText().toString());
                        assertEquals(5, editor.getSelectionStart());
                        assertEquals(2, editor.getSelectionEnd());
                    });
                    SystemClock.sleep(16);
                } while (SystemClock.uptimeMillis() < until);
            } finally {
                window.onActivity(activity -> {
                    editor.removeOnLayoutChangeListener(observed);
                    ViewGroup parent = held.getAndSet(null);
                    if (parent != null) parent.suppressLayout(false);
                });
            }
            // A subsequent genuine Clear must still be able to show the IME.
            button(window, "Clear search", clear -> assertTrue(clear.performClick()));
            whenVisible(window, EditText.class, e -> e == editor && e.length() == 0 && imeSettled(e, true),
                    e -> assertSame(buffer.get(), e.getText()));
        }
    }

    @Test public void systemBackFromUnavailableSettingsRestoresTheLibrarySort() {
        org.junit.Assume.assumeTrue("selected system Back bridge requires API 33+", android.os.Build.VERSION.SDK_INT >= 33);
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", b -> assertTrue(b.performClick()));
            whenVisible(window, Button.class, b -> b.isEnabled() && b.getText().toString().startsWith("Sort documents · "),
                    sort -> assertTrue(sort.performClick()));
            button(window, "Name A–Z", b -> assertTrue(b.performClick()));
            button(window, "Sort documents · Name A–Z", b -> {});
            button(window, "Settings", b -> assertTrue(b.performClick()));
            button(window, "Back to Home", b -> assertTrue(b.hasWindowFocus()));
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
            button(window, "Sort documents · Name A–Z", b -> {
                assertTrue(b.hasWindowFocus());
                assertNull(find(b.getRootView(), Button.class, v -> "Back to Home".contentEquals(v.getText())));
            });
        }
    }

    // Select a roomy compact slot for the wrapped stock action, or an explicitly
    // clamped fixture for the direct-editor fallback. Don't infer success from width alone.
    @Test public void idleFindActionFitsTheFieldAndReopensTheSameEditor() {
        String fixture = InstrumentationRegistry.getArguments().getString("alldocLibrary.searchSlot");
        boolean wide = "wide".equals(fixture);
        boolean clamped = "clamped".equals(fixture);
        org.junit.Assume.assumeTrue("requires wide, compact (wrapped) or clamped search slot",
                wide || "compact".equals(fixture) || clamped);
        Instrumentation runner = InstrumentationRegistry.getInstrumentation();
        boolean verifyIme = "true".equals(InstrumentationRegistry.getArguments().getString("alldocLibrary.requireDockedIme"));
        if (verifyIme) assertTrue("docked IME qualification requires API 30+", android.os.Build.VERSION.SDK_INT >= 30);
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", b -> assertTrue(b.performClick()));
            activateIdleSearch(window);
            AtomicReference<EditText> field = new AtomicReference<>();
            AtomicReference<Editable> buffer = new AtomicReference<>();
            button(window, "Close search", close -> {
                EditText editor = find(close.getRootView(), EditText.class, EditText::hasFocus);
                assertNotNull(editor);
                field.set(editor);
                buffer.set(editor.getText());
            });
            whenVisible(window, Button.class, b -> b.getText().toString().startsWith("Sort documents · "),
                    sort -> assertTrue(sort.performClick()));
            button(window, "Done sorting", done -> assertTrue(done.performClick()));
            whenVisible(window, Button.class, b -> b.getText().toString().startsWith("Sort documents · ")
                    && !field.get().isLayoutRequested() && (!verifyIme || imeSettled(b, false)), sort -> {
                EditText editor = field.get();
                View root = sort.getRootView();
                assertSame(editor, find(root, EditText.class, e -> "Find documents".equals(e.getContentDescription())));
                assertSame(buffer.get(), editor.getText());
                assertFalse(editor.hasFocus());
                assertNull(find(root, Button.class, b -> "Close search".contentEquals(b.getText())));
                View action = find(root, View.class, v -> v.isClickable() && !(v instanceof EditText)
                        && "Find documents".equals(v.getContentDescription()));
                View slot = (View) editor.getParent();
                float density = editor.getResources().getDisplayMetrics().density;
                int target = Math.round(48 * density);
                assertEquals("unexpected measured Find slot width " + slot.getWidth(), wide,
                        slot.getWidth() - slot.getPaddingLeft() - slot.getPaddingRight() >= target + Math.round(128 * density));
                if (!clamped) {
                    assertNotNull("missing Find action", action);
                    android.graphics.Rect hit = new android.graphics.Rect(), edit = new android.graphics.Rect();
                    assertTrue(action.getGlobalVisibleRect(hit));
                    assertTrue(editor.getGlobalVisibleRect(edit));
                    assertTrue("clipped touch target", hit.width() >= target && hit.height() >= target);
                    if (wide) {
                        assertTrue("not inline at the leading edge", hit.top < edit.bottom && hit.bottom > edit.top
                                && (editor.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL
                                        ? edit.right <= hit.left : hit.right <= edit.left));
                    } else {
                        assertTrue("Find should wrap below the editor", hit.top >= edit.bottom);
                        android.graphics.Rect frame = new android.graphics.Rect();
                        assertTrue(slot.getGlobalVisibleRect(frame));
                        assertTrue("Find outside its field", frame.contains(hit));
                    }
                    assertTrue(action.isFocusable());
                    android.view.accessibility.AccessibilityNodeInfo node = action.createAccessibilityNodeInfo();
                    try {
                        assertTrue("missing accessible Find name", "Find documents".contentEquals(
                                node.getContentDescription() != null ? node.getContentDescription() : String.valueOf(node.getText())));
                        assertTrue(node.isEnabled() && node.isClickable());
                        assertTrue(node.getActionList().contains(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK));
                    } finally {
                        node.recycle();
                    }
                    assertTrue(action.requestFocusFromTouch());
                    assertSame(action, sort.getRootView().findFocus());
                    // Retiring a keyboard-focused action on a text change must not
                    // start editing. Its replacement still requires explicit activation.
                    editor.getText().append("x");
                    assertFalse(action.isShown());
                    assertFalse(editor.hasFocus());
                    editor.getText().clear();
                    assertTrue(action.isShown());
                    assertTrue(action.requestFocusFromTouch());
                    assertSame(action, sort.getRootView().findFocus());
                } else {
                    assertNull("clamped slot must not expose a clipped action", action);
                    assertTrue("fixture has space for a full target; use compact",
                            slot.getWidth() - slot.getPaddingLeft() - slot.getPaddingRight() < target
                            || slot.getHeight() - editor.getBottom() - slot.getPaddingBottom() < target);
                    assertTrue(editor.requestFocus());
                }
            });
            if (!clamped) runner.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER);
            whenVisible(window, Button.class, b -> "Close search".contentEquals(b.getText())
                    && (clamped || !verifyIme || imeSettled(b, true)), close -> {
                assertTrue(field.get().hasFocus());
                assertSame(buffer.get(), field.get().getText());
                assertNull(find(close.getRootView(), View.class, v -> v.isClickable() && !(v instanceof EditText)
                        && "Find documents".equals(v.getContentDescription())));
            });
        }
    }

    @Test public void systemBackKeepsSearchBufferAndSelectionAcrossEditingVisits() {
        org.junit.Assume.assumeTrue("app Back requires API 33+", android.os.Build.VERSION.SDK_INT >= 33);
        Instrumentation runner = InstrumentationRegistry.getInstrumentation();
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", b -> assertTrue(b.performClick()));
            activateIdleSearch(window);
            AtomicReference<EditText> field = new AtomicReference<>();
            AtomicReference<Editable> buffer = new AtomicReference<>();
            button(window, "Close search", close -> {
                EditText editor = find(close.getRootView(), EditText.class, EditText::hasFocus);
                assertNotNull(editor);
                field.set(editor);
                buffer.set(editor.getText());
                InputConnection input = editor.onCreateInputConnection(new EditorInfo());
                assertTrue(input.commitText("report", 1));
                assertTrue(input.setSelection(5, 2));
            });
            for (int visit = 0; visit < 2; visit++) {
                boolean refocus = visit != 0;
                whenVisible(window, Button.class, b -> isTrailingClear(b, field.get()), clear -> {
                    EditText editor = field.get();
                    if (refocus) assertTrue(editor.requestFocus());
                    assertTrue(editor.hasFocus());
                    editor.onEditorAction(EditorInfo.IME_ACTION_SEARCH);
                });
                // Send Activity Back, not the first Back that some IMEs consume.
                whenVisible(window, Button.class, b -> isTrailingClear(b, field.get()) && imeSettled(b, false),
                        clear -> assertTrue(field.get().hasFocus()));
                runner.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
                whenVisible(window, Button.class, b -> isTrailingClear(b, field.get()) && !field.get().hasFocus(), clear -> {
                    assertSame(field.get(), find(clear.getRootView(), EditText.class,
                            e -> "Find documents".equals(e.getContentDescription())));
                    assertSame(buffer.get(), field.get().getText());
                    assertEquals("report", buffer.get().toString());
                    assertEquals(5, field.get().getSelectionStart());
                    assertEquals(2, field.get().getSelectionEnd());
                });
            }
        }
    }

    @Test public void keyboardBackFromEmptySearchReturnsFocusToTheInlineFindAction() {
        org.junit.Assume.assumeTrue("app Back requires API 33+", android.os.Build.VERSION.SDK_INT >= 33);
        org.junit.Assume.assumeTrue("requires space for Find even before the editing row expands",
                "inline".equals(InstrumentationRegistry.getArguments().getString("alldocLibrary.editingBackTarget")));
        Instrumentation runner = InstrumentationRegistry.getInstrumentation();
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", b -> assertTrue(b.performClick()));
            activateIdleSearch(window);
            AtomicReference<EditText> field = new AtomicReference<>();
            button(window, "Close search", close -> {
                EditText editor = find(close.getRootView(), EditText.class, EditText::hasFocus);
                assertNotNull(editor);
                field.set(editor);
                assertTrue(editor.requestFocusFromTouch());
                assertFalse(editor.isInTouchMode());
                View slot = (View) editor.getParent();
                float density = editor.getResources().getDisplayMetrics().density;
                assertTrue(slot.getWidth() - slot.getPaddingLeft() - slot.getPaddingRight()
                        >= Math.round(48 * density) + Math.round(128 * density));
                editor.onEditorAction(EditorInfo.IME_ACTION_SEARCH);
            });
            whenVisible(window, Button.class, b -> "Close search".contentEquals(b.getText()) && imeSettled(b, false),
                    close -> assertSame(field.get(), close.getRootView().findFocus()));
            runner.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
            whenVisible(window, View.class, v -> !(v instanceof EditText) && v.isFocused() && v.isClickable()
                    && "Find documents".equals(v.getContentDescription()), find -> {
                assertTrue(find.hasWindowFocus() && field.get().isAttachedToWindow());
                assertFalse(field.get().hasFocus());
            });
            runner.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER);
            button(window, "Close search", close -> assertSame(field.get(), close.getRootView().findFocus()));
        }
    }

    @Test public void dormantSearchLetsSystemBackThroughAndRefocusStartsANewVisit() {
        org.junit.Assume.assumeTrue("selected system Back bridge requires API 33+", android.os.Build.VERSION.SDK_INT >= 33);
        Instrumentation runner = InstrumentationRegistry.getInstrumentation();
        try (ActivityScenario<Activity> window = launchHome()) {
            button(window, "Library", b -> assertTrue(b.performClick()));
            activateIdleSearch(window);
            AtomicReference<EditText> field = new AtomicReference<>();
            AtomicReference<Editable> buffer = new AtomicReference<>();
            button(window, "Close search", b -> {
                EditText editor = find(b.getRootView(), EditText.class, EditText::hasFocus);
                assertNotNull(editor);
                assertEquals("Find documents", editor.getContentDescription());
                field.set(editor);
                buffer.set(editor.getText());
            });
            whenVisible(window, Button.class, b -> b.isEnabled() && b.getText().toString().startsWith("Sort documents · "),
                    sort -> assertTrue(sort.performClick()));
            button(window, "Done sorting", done -> {
                assertFalse(field.get().hasFocus());
                assertNull(find(done.getRootView(), Button.class, b -> "Close search".contentEquals(b.getText())));
                assertTrue(done.performClick());
            });
            whenVisible(window, Button.class, b -> b.getText().toString().startsWith("Sort documents · "), sort -> {
                EditText editor = find(sort.getRootView(), EditText.class, e -> "Find documents".equals(e.getContentDescription()));
                assertSame(field.get(), editor);
                assertSame(buffer.get(), editor.getText());
                assertFalse(editor.hasFocus());
                assertNull(find(sort.getRootView(), Button.class, b -> "Close search".contentEquals(b.getText())));
                assertTrue(editor.requestFocus());
            });
            button(window, "Close search", close -> {
                assertTrue(field.get().hasFocus());
                assertSame(buffer.get(), field.get().getText());
            });
            whenVisible(window, Button.class, b -> b.isEnabled() && b.getText().toString().startsWith("Sort documents · "),
                    sort -> assertTrue(sort.performClick()));
            whenVisible(window, Button.class, b -> "Done sorting".contentEquals(b.getText()) && imeSettled(b, false),
                    done -> assertFalse(field.get().hasFocus()));
            runner.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
            whenVisible(window, Button.class, b -> b.getText().toString().startsWith("Sort documents · ") && imeSettled(b, false),
                    sort -> {
                        assertSame(buffer.get(), field.get().getText());
                        assertTrue(field.get().isAttachedToWindow());
                        assertFalse(field.get().hasFocus());
                        assertNull(find(sort.getRootView(), Button.class, b -> "Close search".contentEquals(b.getText())));
                    });
            AtomicReference<Activity> activity = new AtomicReference<>();
            window.onActivity(activity::set);
            runner.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
            // A root Back can finish the Activity or move its task to the background.
            AtomicReference<Stage> stage = new AtomicReference<>();
            long end = SystemClock.uptimeMillis() + 5000;
            do {
                runner.runOnMainSync(() -> stage.set(ActivityLifecycleMonitorRegistry.getInstance()
                        .getLifecycleStageOf(activity.get())));
                if (stage.get() == Stage.STOPPED || stage.get() == Stage.DESTROYED) return;
                SystemClock.sleep(16);
            } while (SystemClock.uptimeMillis() < end);
            fail("The dormant field consumed Back; Library Activity remained " + stage.get());
        }
    }

    // Strict mode requires two actual inset samples. Hardware-only input is not a docked IME pass.
    private static boolean imeSettled(View view, boolean docked) {
        WindowInsets insets = view.getRootWindowInsets();
        if (insets == null || !view.hasWindowFocus()) return false;
        int ime = WindowInsets.Type.ime();
        return docked ? insets.isVisible(ime) && insets.getInsets(ime).bottom > 0
                : !insets.isVisible(ime) && insets.getInsets(ime).bottom == 0;
    }

    private static ActivityScenario<Activity> launchHome() {
        Instrumentation runner = InstrumentationRegistry.getInstrumentation();
        assertEquals(ReaderGeometryTarget.APP, runner.getTargetContext().getPackageName());
        assertEquals(ReaderGeometryTarget.TEST, runner.getContext().getPackageName());
        Intent home = new Intent(Intent.ACTION_MAIN)
                .setClassName(ReaderGeometryTarget.APP, ReaderGeometryTarget.MANAGED)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return ActivityScenario.launch(home);
    }

    private static void activateIdleSearch(ActivityScenario<Activity> window) {
        whenVisible(window, EditText.class, e -> e.hasWindowFocus() && e.isLaidOut()
                && "Find documents".equals(e.getContentDescription()), editor -> {
            View slot = (View) editor.getParent();
            View action = find(slot, View.class, v -> v != editor && v.isEnabled() && v.isClickable()
                    && "Find documents".equals(v.getContentDescription()));
            if (action != null) {
                assertTrue(action.performClick());
            } else {
                // Deliver through the current window, not straight to EditText. An overlay
                // intercepting a tap on the visible field must fail the focus/Close assertion.
                View decor = editor.getRootView();
                assertTrue(decor.hasWindowFocus());
                Rect visible = new Rect();
                assertTrue(editor.getLocalVisibleRect(visible) && !visible.isEmpty());
                int[] fieldAt = new int[2], decorAt = new int[2];
                editor.getLocationInWindow(fieldAt);
                decor.getLocationInWindow(decorAt);
                float x = fieldAt[0] - decorAt[0] + visible.exactCenterX();
                float y = fieldAt[1] - decorAt[1] + visible.exactCenterY();
                long down = SystemClock.uptimeMillis();
                for (int phase : new int[] {MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
                    MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), phase, x, y, 0);
                    event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
                    try { assertTrue(decor.dispatchTouchEvent(event)); }
                    finally { event.recycle(); }
                }
            }
        });
    }

    private static void button(ActivityScenario<Activity> window, String name, Consumer<Button> check) {
        whenVisible(window, Button.class, b -> name.contentEquals(b.getText()), check);
    }

    private static void documentRow(ActivityScenario<Activity> window, String caption, Consumer<View> check) {
        whenMounted(window, root -> LibraryPagingInstrumentationTest.documentRow(root, caption, null), check, "document row");
    }

    private static <T extends View> void whenVisible(ActivityScenario<Activity> window, Class<T> type,
            Predicate<T> match, Consumer<T> check) {
        whenMounted(window, root -> find(root, type, match), check, type.getSimpleName());
    }

    private static <T extends View> void whenMounted(ActivityScenario<Activity> window,
            java.util.function.Function<View, T> lookup, Consumer<T> check, String description) {
        long end = SystemClock.uptimeMillis() + 5000;
        AtomicReference<T> found = new AtomicReference<>();
        do {
            window.onActivity(activity -> {
                T view = lookup.apply(activity.findViewById(android.R.id.content));
                if (view != null) {
                    check.accept(view);
                    found.set(view);
                }
            });
            if (found.get() != null) return;
            SystemClock.sleep(16);
        } while (SystemClock.uptimeMillis() < end);
        throw new AssertionError("Timed out waiting for visible " + description);
    }

    private static <T extends View> T find(View v, Class<T> type, Predicate<T> match) {
        if (v == null || !v.isShown()) return null;
        if (type.isInstance(v) && match.test(type.cast(v))) return type.cast(v);
        if (v instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) v;
            for (int i = 0; i < group.getChildCount(); i++) {
                T child = find(group.getChildAt(i), type, match);
                if (child != null) return child;
            }
        }
        return null;
    }
}

// Pixel checks for the authored office guide and the retained stock mixed-page reference.
final class OfficeGuidePixels {
    interface Scanline { void read(int y, int[] argb); }

    // source46 physical base-128 and base-256: semantic mixed.pdf and authored
    // mixed-reference.pdf (359074be…) yielded identical pixels at both sizes.
    // Dimensions then top-down ARGB words, big endian. Not PNG-file digests.
    static void assertStockMixedFit(int w, int h, Scanline source) throws Exception {
        if (w != h || (w != 128 && w != 256)) throw new AssertionError("expected 128 or 256 stock fit");
        RowDigest digest = new RowDigest(w, h);
        int[] row = new int[w];
        for (int y = 0; y < h; y++) {
            source.read(y, row);
            digest.add(row);
        }
        String actual = String.format(java.util.Locale.ROOT, "%064x", new java.math.BigInteger(1, digest.sha.digest()));
        String expected = w == 128 ? "fc96676b48539102765ef32702fdf353f22a2b48a2b1ec387f1b66524e84b94c"
                : "c09353b3456554cbb45517290af6fcd82264387cba6625015011ddac962204b9";
        if (!expected.equals(actual)) throw new AssertionError(w + "px stock mixed PDF: expected " + expected + ", got " + actual);
    }

    // Row-major DeviceRGB samples in object 5 of the 128pt scan.pdf and mixed.pdf.
    private static final int[] SCAN_COLORS = {0xffffffff, 0xff010203, 0xfff00080, 0xff008820};

    static void checkDarkMixed(int side, Scanline source) {
        // mixed.pdf: blank paper, solid ink rectangle, then the four picture quadrants.
        int[] xs = {8, 16, 76, 100, 76, 100}, ys = {8, 112, 28, 28, 52, 52};
        int[] row = new int[side];
        for (int i = 0; i < xs.length; i++) {
            int want = i == 0 ? 0xff000000 : i == 1 ? 0xffeeeeee : SCAN_COLORS[i - 2];
            int x = xs[i] * side / 128, y = ys[i] * side / 128;
            source.read(y, row);
            if (row[x] != want) throw new AssertionError("mixed PDF dark control at " + x + "," + y
                    + ": expected " + Integer.toHexString(want) + ", got " + Integer.toHexString(row[x]));
        }
    }

    static void checkScanSwatches(int side, Scanline source) {
        int[] row = new int[side];
        for (int q = 0; q < 4; q++) {
            int x = (q % 2 == 0 ? 1 : 3) * side / 4, y = (q < 2 ? 1 : 3) * side / 4;
            source.read(y, row);
            if (row[x] != SCAN_COLORS[q]) throw new AssertionError("scan PDF changed authored quadrant " + q);
        }
    }

    static boolean isCenteredSquareFit(int bodyWidth, int bodyHeight, int left, int top, int width, int height) {
        int side = Math.min(bodyWidth, bodyHeight);
        return side >= 64 && width == side && height == side
                && left == (bodyWidth - side) / 2 && top == (bodyHeight - side) / 2;
    }

    static float[] stockRegionMatrix(int fullW, int fullH, int pageW, int pageH,
            int x, int y, int w, int h) {
        // Match the retained PageRegion's float endpoints and PdfDocument's double division.
        float left = (float) x / fullW, top = (float) y / fullH;
        float dx = (float) (x + w) / fullW - left, dy = (float) (y + h) / fullH - top;
        return new float[]{(float) ((double) w / pageW / dx), 0, (float) (-(double) left * w / dx),
                0, (float) ((double) h / pageH / dy), (float) (-(double) top * h / dy), 0, 0, 1};
    }

    static void compareCrop(int w, int h, int x, int y, Scanline expected, Scanline actual) {
        int[] want = new int[w], got = new int[w];
        for (int i = 0; i < h; i++) {
            expected.read(i, want);
            actual.read(i, got);
            for (int j = 0; j < w; j++) if (want[j] != got[j])
                throw new AssertionError("stock page (" + (x + j) + "," + (y + i) + "): expected "
                        + Integer.toHexString(want[j]) + ", got " + Integer.toHexString(got[j]));
        }
    }

    // Top-down page points: each authored line starts at x=42.
    private static final int[] BASELINE = {80, 270, 312, 354, 396};
    private static final int[] RIGHT = {257, 182, 259, 329, 374};

    static byte[] fingerprint(int w, int h, int banner, Scanline source) throws Exception {
        int[] leftInk = {w, w, w, w, w}, rightInk = {-1, -1, -1, -1, -1};
        int[] row = new int[w];
        RowDigest digest = new RowDigest(w, h);
        for (int y = 0; y < h; y++) {
            source.read(y, row);
            int py = (int) (800L * y / h);
            // Flat areas between the banner, title and body lines. Leave a few device pixels
            // around the color edge for resampling at small sizes.
            if ((py < 40 || py > 100 && py < 240 || py > 412)
                    && Math.abs(800L * y - 220L * h) > 4L * 800 + 2L * h) {
                int fill = py < 220 ? banner : 0xffffffff;
                for (int x = w / 16; x < w - w / 16; x++) {
                    if (!near(row[x], fill)) throw new AssertionError("unexpected page fill at " + x + "," + y);
                }
            }
            for (int i = 0; i < BASELINE.length; i++) {
                if (py < BASELINE[i] - (i == 0 ? 26 : 18) || py > BASELINE[i] + 5) continue;
                for (int x = 0; x < w; x++) {
                    int c = row[x], r = c >>> 16 & 255, g = c >>> 8 & 255, b = c & 255;
                    boolean ink = i == 0 ? r > (banner >>> 16 & 255) + 30 && g > (banner >>> 8 & 255) + 30
                            && b > (banner & 255) + 30 : Math.max(r, Math.max(g, b)) < 222;
                    if (ink && c >>> 24 == 255) {
                        leftInk[i] = Math.min(leftInk[i], x);
                        rightInk[i] = Math.max(rightInk[i], x);
                    }
                }
            }
            digest.add(row);
        }
        for (int i = 0; i < BASELINE.length; i++) {
            if (rightInk[i] < 0 || Math.abs(600L * leftInk[i] / w - 42) > 10
                    || Math.abs(600L * rightInk[i] / w - RIGHT[i]) > 14)
                throw new AssertionError("missing or misplaced office guide text at baseline " + BASELINE[i]);
        }
        return digest.sha.digest();
    }

    private static final class RowDigest {
        final java.security.MessageDigest sha;
        final java.nio.ByteBuffer packed;
        final java.nio.IntBuffer words;

        RowDigest(int w, int h) throws java.security.NoSuchAlgorithmException {
            sha = java.security.MessageDigest.getInstance("SHA-256");
            sha.update(java.nio.ByteBuffer.allocate(8).putInt(w).putInt(h).array());
            packed = java.nio.ByteBuffer.allocate(Math.multiplyExact(w, 4));
            words = packed.asIntBuffer();
        }

        void add(int[] row) {
            words.rewind();
            words.put(row);
            sha.update(packed.array());
        }
    }

    // The expected offset comes from keyboard moves on the 2× page, never the worker receipt.
    static byte[] checkDetail(int fitW, int fitH, int w, int h, int y0, int banner, Scanline source)
            throws java.security.NoSuchAlgorithmException {
        int fullW = Math.multiplyExact(fitW, 2), fullH = Math.multiplyExact(fitH, 2);
        if (w < 64 || h < 64 || w > fullW || h >= fullH || y0 < 0 || y0 > fullH - h)
            throw new AssertionError("expected a vertically pannable detail image");
        int x0 = (fullW - w) / 2, edge = Math.round(fullH * (220f / 800));
        RowDigest digest = new RowDigest(w, h);
        // Pixel intervals whose page-space x is in [116, 162).
        long wordLeft = (116L * fullW + 599) / 600 - x0, wordRight = (162L * fullW + 599) / 600 - x0;
        int wordInk = 0, wordPaper = 0, wordSamples = 0;
        int[] row = new int[w], leftInk = new int[BASELINE.length], rightInk = new int[BASELINE.length];
        java.util.Arrays.fill(leftInk, Integer.MAX_VALUE);
        java.util.Arrays.fill(rightInk, -1);
        for (int y = 0; y < h; y++) {
            source.read(y, row);
            digest.add(row);
            int py = (int) (800L * (y0 + y) / fullH);
            if (Math.abs(y0 + y - edge) <= 3) continue;
            int line = -1;
            for (int i = 0; i < BASELINE.length; i++)
                if (800L * (y0 + y + 1) > (long) (BASELINE[i] - (i == 0 ? 26 : 18)) * fullH
                        && py <= BASELINE[i] + (i == 0 ? 9 : 6)) line = i;
            int fill = py < 220 ? banner : 0xffffffff;
            for (int x = 1; x < w - 1; x++) {
                boolean paper = near(row[x], fill);
                // The word "Present" spans x=111..167 on the 354pt baseline.
                // Its interior contains both ink and paper, even when line ends look right.
                if (py >= 342 && py < 356 && x >= wordLeft && x < wordRight) {
                    wordSamples++;
                    // Below four raster rows per word band, antialiasing reaches
                    // even the gaps between letters. Count near-white gaps only
                    // for this word test; the authored flat fills stay exact.
                    boolean lowCoverage = 14L * fullH <= 4L * 800 && row[x] >>> 24 == 255
                            && (row[x] >>> 16 & 255) >= 248 && (row[x] >>> 8 & 255) >= 248 && (row[x] & 255) >= 248;
                    if (paper || lowCoverage) wordPaper++;
                    else if (bodyInk(row[x])) wordInk++;
                }
                if (paper) continue;
                int px = (int) (600L * (x0 + x) / fullW);
                if (line < 0 || 600L * (x0 + x + 1) <= 40L * fullW || px > RIGHT[line] + 4)
                    throw new AssertionError("unexpected detail pixels at page point " + px + "," + py);
                int c = row[x], r = c >>> 16 & 255, g = c >>> 8 & 255, b = c & 255;
                boolean ink = line == 0 ? Math.min(r, Math.min(g, b)) > 170
                                        : bodyInk(c);
                if (ink) {
                    leftInk[line] = Math.min(leftInk[line], px);
                    rightInk[line] = Math.max(rightInk[line], px);
                }
            }
        }
        int checks = 0;
        for (int i = 0; i < BASELINE.length; i++) {
            // Validate only fully visible vertical bands. Horizontal edges may be clipped.
            if (800L * y0 > (long) (BASELINE[i] - 27) * fullH
                    || 800L * (y0 + h) < (long) (BASELINE[i] + (i == 0 ? 10 : 7)) * fullH) continue;
            int left = Math.max(42, (int) (600L * x0 / fullW));
            int right = Math.min(RIGHT[i], (int) (600L * (x0 + w) / fullW));
            if (right - left < 36) continue;
            if (rightInk[i] < 0 || Math.abs(leftInk[i] - left) > 14 || Math.abs(rightInk[i] - right) > 14)
                throw new AssertionError("missing or misplaced detail text at page baseline " + BASELINE[i]);
            checks++;
        }
        if (wordLeft >= 1 && wordRight <= w - 1
                && 800L * y0 <= 342L * fullH && 800L * (y0 + h) >= 356L * fullH
                && (wordSamples == 0 || 16L * wordInk < wordSamples || 4L * wordPaper < wordSamples))
            throw new AssertionError("missing or obscured Present in the guide instructions");
        if (checks == 0) throw new AssertionError("fixture crop must contain an identifiable text line");
        return digest.sha.digest();
    }

    private static boolean bodyInk(int c) {
        return (c >>> 24) == 255 && Math.max(c >>> 16 & 255, Math.max(c >>> 8 & 255, c & 255)) < 222;
    }

    private static boolean near(int a, int b) {
        return a >>> 24 == 255 && Math.abs((a >>> 16 & 255) - (b >>> 16 & 255)) <= 1
                && Math.abs((a >>> 8 & 255) - (b >>> 8 & 255)) <= 1 && Math.abs((a & 255) - (b & 255)) <= 1;
    }
}
