// SPDX-License-Identifier: Apache-2.0
package io.smallthingz.alldoc.qualification;

import android.graphics.Rect;
import android.os.Bundle;
import android.view.View;
import android.view.ViewParent;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Read-only observations for the two original runners; no text, input or layout mutation. */
public final class LibraryFailureBounds {
    private LibraryFailureBounds() {}

    public static boolean requested(Bundle args) {
        return "true".equals(args.getString("alldocLibrary.captureBounds"));
    }

    public static Bundle read(View content, View status, View retry) throws JSONException {
        if (status == retry || !contains(content, status) || !contains(content, retry))
            throw new IllegalStateException("expected two separate widgets inside this window's content");
        if (!content.hasWindowFocus() || content.getDisplay() == null)
            throw new IllegalStateException("expected a focused window on an attached display");
        JSONObject out = new JSONObject().put("schema", 1)
                .put("display_id", content.getDisplay().getDisplayId())
                .put("root_width_px", content.getRootView().getWidth())
                .put("root_height_px", content.getRootView().getHeight())
                .put("ui_mode", content.getResources().getConfiguration().uiMode)
                .put("package", content.getContext().getPackageName())
                .put("density_dpi", content.getResources().getDisplayMetrics().densityDpi)
                .put("font_scale", (double) content.getResources().getConfiguration().fontScale)
                .put("locales", content.getResources().getConfiguration().getLocales().toLanguageTags())
                .put("content", bounds(content)).put("status", bounds(status)).put("retry", bounds(retry));
        Bundle result = new Bundle();
        result.putString("alldoc.library.initial_error_bounds", out.toString());
        return result;
    }

    private static boolean contains(View content, View child) {
        for (ViewParent p = child.getParent(); p != null; p = p.getParent()) {
            if (p == content) return true;
        }
        return false;
    }

    private static JSONObject bounds(View v) throws JSONException {
        for (ViewParent p = v.getParent(); p instanceof View; p = p.getParent()) {
            if (p.isLayoutRequested()) throw new IllegalStateException("ancestor layout pending");
        }
        Rect r = new Rect();
        if (!v.isAttachedToWindow() || !v.isShown() || !v.isLaidOut() || v.isLayoutRequested()
                || !v.getGlobalVisibleRect(r) || r.isEmpty())
            throw new IllegalStateException("expected settled visible widget bounds");
        return new JSONObject().put("visible_in_root_px", new JSONArray()
                .put(r.left).put(r.top).put(r.right).put(r.bottom))
                .put("measured_width_px", v.getMeasuredWidth()).put("measured_height_px", v.getMeasuredHeight())
                .put("direction", v.getLayoutDirection());
    }
}
