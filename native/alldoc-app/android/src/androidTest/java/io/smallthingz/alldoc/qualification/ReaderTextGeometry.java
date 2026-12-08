// SPDX-License-Identifier: Apache-2.0
package io.smallthingz.alldoc.qualification;

import android.app.Activity;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Looper;
import android.text.Editable;
import android.text.Layout;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Read an already mounted Reader on its original UI thread. No launch, listener,
 * text/selection mutation, clipboard access, new View or substitute text layout.
 * This helper does not attest APK provenance, ActionId/visit, RESUMED, gestures
 * or Copy affordance. Exact text/hint matching is not a retained-owner token.
 */
public final class ReaderTextGeometry {
    private ReaderTextGeometry() {}

    public static JSONObject capture(Activity activity, String expectedText, String expectedHint)
            throws JSONException {
        require(Looper.myLooper() == Looper.getMainLooper(), "main thread required");
        require(expectedText != null && !expectedText.isEmpty() && expectedText.length() <= 32768,
                "bounded published text required");
        require(expectedHint != null && !expectedHint.isEmpty(), "published field name required");
        require(activity != null && activity.getWindow() != null, "original Activity required");
        View decor = activity.getWindow().getDecorView();
        live(activity, decor);
        ArrayDeque<View> pending = new ArrayDeque<>();
        pending.add(decor);
        TextView field = null;
        int visited = 0;
        while (!pending.isEmpty()) {
            require(++visited <= 2048, "view tree exceeds observation bound");
            View view = pending.removeLast();
            if (view instanceof TextView) {
                TextView candidate = (TextView) view;
                if (candidate.isShown() && expectedText.contentEquals(candidate.getText())
                        && expectedHint.contentEquals(orEmpty(candidate.getHint()))) {
                    require(field == null, "ambiguous Reader field");
                    field = candidate;
                }
            }
            if (view instanceof ViewGroup) {
                ViewGroup group = (ViewGroup) view;
                require(group.getChildCount() <= 2048 - visited - pending.size(),
                        "view tree exceeds observation bound");
                for (int i = 0; i < group.getChildCount(); i++) pending.add(group.getChildAt(i));
            }
        }
        require(field != null, "published Reader field not found");
        owned(field, decor);
        CharSequence buffer = field.getText();
        Layout layout = field.getLayout();
        require(layout != null && layout.getText() == buffer && !field.isLayoutRequested(),
                "native layout not settled on the current buffer");
        require(layout.getLineCount() <= 1024, "line count exceeds observation bound");
        int start = field.getSelectionStart(), end = field.getSelectionEnd();
        require((start == -1 && end == -1) ||
                (start >= 0 && start <= buffer.length() && end >= 0 && end <= buffer.length()),
                "inconsistent native selection");
        int[] screen = new int[2];
        field.getLocationOnScreen(screen);
        Rect visible = new Rect();
        require(field.getGlobalVisibleRect(visible), "field has no visible bounds");
        Rect window = new Rect();
        decor.getWindowVisibleDisplayFrame(window);
        JSONArray lines = new JSONArray();
        for (int line = 0; line < layout.getLineCount(); line++) {
            lines.put(new JSONObject()
                    .put("start_utf16", layout.getLineStart(line))
                    .put("end_utf16", layout.getLineEnd(line))
                    .put("visible_end_utf16", layout.getLineVisibleEnd(line))
                    .put("top", layout.getLineTop(line)).put("bottom", layout.getLineBottom(line))
                    .put("baseline", layout.getLineBaseline(line))
                    .put("left", layout.getLineLeft(line)).put("right", layout.getLineRight(line))
                    .put("paragraph_direction", layout.getParagraphDirection(line))
                    .put("ellipsis_start", layout.getEllipsisStart(line))
                    .put("ellipsis_count", layout.getEllipsisCount(line)));
        }
        android.graphics.Paint.FontMetricsInt font = field.getPaint().getFontMetricsInt();
        JSONObject result = new JSONObject()
                .put("package", activity.getPackageName()).put("activity", activity.getClass().getName())
                .put("sdk", android.os.Build.VERSION.SDK_INT)
                .put("text_utf16_units", buffer.length()).put("text_utf16be_sha256", digest(buffer))
                .put("selection_start_utf16", start).put("selection_end_utf16", end)
                .put("selection_bounds_layout_local", selectionBounds(layout, start, end))
                .put("screen_bounds", rect(new Rect(screen[0], screen[1],
                        screen[0] + field.getWidth(), screen[1] + field.getHeight())))
                .put("visible_root_coordinates", rect(visible))
                .put("window_visible_screen_coordinates", rect(window))
                .put("layout_width", layout.getWidth()).put("layout_height", layout.getHeight())
                .put("lines_layout_local", lines)
                .put("compound_padding", new JSONArray(new int[] {field.getCompoundPaddingLeft(),
                        field.getCompoundPaddingTop(), field.getCompoundPaddingRight(), field.getCompoundPaddingBottom()}))
                .put("total_padding", new JSONArray(new int[] {field.getTotalPaddingLeft(),
                        field.getTotalPaddingTop(), field.getTotalPaddingRight(), field.getTotalPaddingBottom()}))
                .put("scroll", new JSONArray(new int[] {field.getScrollX(), field.getScrollY()}))
                .put("text_size_px", field.getTextSize())
                .put("font_metrics", new JSONArray(new int[] {font.top, font.ascent, font.descent, font.bottom, font.leading}))
                .put("include_font_padding", field.getIncludeFontPadding())
                .put("line_spacing_extra", field.getLineSpacingExtra())
                .put("line_spacing_multiplier", field.getLineSpacingMultiplier())
                .put("density", field.getResources().getDisplayMetrics().density)
                .put("font_scale", field.getResources().getConfiguration().fontScale)
                .put("layout_direction", field.getLayoutDirection()).put("text_direction", field.getTextDirection())
                .put("text_alignment", field.getTextAlignment())
                .put("scope", "Read-only settled native layout; line rectangles are not screen rectangles or glyph ink bounds. Selection offsets are observed, not set.");
        // Do not return a mixed snapshot after teardown, replacement or relayout.
        live(activity, decor);
        owned(field, decor);
        require(field.getText() == buffer && field.getLayout() == layout && !field.isLayoutRequested()
                && expectedText.contentEquals(buffer) && expectedHint.contentEquals(orEmpty(field.getHint()))
                && field.getSelectionStart() == start && field.getSelectionEnd() == end,
                "Reader changed during observation");
        return result;
    }

    // A bidi or multiline highlight can have several contours. Return their
    // enclosing box in Layout coordinates, preserving endpoint order in the receipt.
    @SuppressWarnings("deprecation") // Use the overload supported on minSdk 28.
    private static Object selectionBounds(Layout layout, int anchor, int focus) throws JSONException {
        if (anchor == focus) return JSONObject.NULL;
        Path highlight = new Path();
        layout.getSelectionPath(Math.min(anchor, focus), Math.max(anchor, focus), highlight);
        if (highlight.isEmpty()) return JSONObject.NULL;
        RectF bounds = new RectF();
        highlight.computeBounds(bounds, true);
        return new JSONArray().put(bounds.left).put(bounds.top).put(bounds.right).put(bounds.bottom);
    }

    private static void live(Activity activity, View decor) {
        require(!activity.isFinishing() && !activity.isDestroyed() && activity.hasWindowFocus()
                && activity.getWindow().getDecorView() == decor && decor.isAttachedToWindow(),
                "original focused window is unavailable");
    }
    private static void owned(TextView field, View decor) {
        require(field.getClass() == TextView.class && field.getRootView() == decor && field.getWindowToken() == decor.getWindowToken()
                && field.isAttachedToWindow() && field.isShown() && field.isEnabled()
                && field.isTextSelectable() && field.getKeyListener() == null
                && field.getTransformationMethod() == null
                && !(field.getText() instanceof Editable), "not the original selectable read-only field");
        // Location + width/height is a screen rectangle only without transforms.
        // Do not silently report an axis-aligned box during an ancestor animation.
        View node = field;
        for (int depth = 0; ; depth++) {
            require(!node.isLayoutRequested(), "pending Reader layout");
            require(depth < 2048 && node.getMatrix().isIdentity() && node.getAnimation() == null,
                    "transformed or animating Reader ancestry");
            if (node == decor) break;
            require(node.getParent() instanceof View, "Reader ancestry changed");
            node = (View) node.getParent();
        }
    }
    private static CharSequence orEmpty(CharSequence text) { return text == null ? "" : text; }
    private static void require(boolean ok, String reason) { if (!ok) throw new IllegalStateException(reason); }
    private static JSONArray rect(Rect r) throws JSONException { return new JSONArray(new int[] {r.left, r.top, r.right, r.bottom}); }
    private static String digest(CharSequence text) {
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i); hash.update((byte) (c >>> 8)); hash.update((byte) c);
            }
            StringBuilder hex = new StringBuilder(64);
            for (byte b : hash.digest()) hex.append(Character.forDigit((b >>> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
}
