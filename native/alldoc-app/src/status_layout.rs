//! Window-local slots for document status and recovery controls.
use native_ui::{layout::LayoutDirection, IRect};

#[derive(Clone, Copy)]
pub(crate) struct StatusLayout {
    pub(crate) title: Option<IRect>,
    pub(crate) reason: IRect,
    pub(crate) choose: Option<IRect>,
    pub(crate) home: Option<IRect>,
}

impl StatusLayout {
    pub(crate) fn new(bounds: IRect, density: f32, font_scale: f32, choose: bool, failure: Option<&str>) -> Self {
        let scale = |s: f32| if s > 0.0 && s.is_finite() { f64::from(s) } else { 1.0 };
        let (d, font) = (scale(density), scale(font_scale).max(1.0));
        let px = |dp: f64| (dp * d).ceil().clamp(1.0, f64::from(i32::MAX)) as i64;
        let (w, h) = (i64::from(bounds.right).max(0), i64::from(bounds.bottom).max(0));
        let rect = |l, t, r, b| IRect::new(l as i32, t as i32, r as i32, b as i32);
        let gap = px(8.0);
        let touch = px(48.0);
        let button = touch.max(px(24.0 * font + 16.0));
        let line = px(24.0 * font);
        let reason_cap = px(80.0 * font);
        // Responsive room budgets, not intrinsic widths for any particular
        // label. The stock host still owns padding, shaping, wrap and clipping.
        let pick_width = 5 * button;
        let back_width = 3 * button;

        // The stock Reader error sheet centers a width-capped column at the bottom,
        // with 24dp side/bottom padding and 12dp body/action gaps. Keep the
        // compact status layout below if the title would cost a recovery action.
        if let Some(message) = failure {
            let pane = w.min(px(640.0));
            let pad = px(24.0);
            let inner = pane - 2 * pad;
            let body_gap = px(12.0);
            if inner >= pick_width && inner >= px(240.0 * font) {
                let left = (w - pane) / 2;
                let (l, r) = (left + pad, left + pane - pad);
                let pair_width = pick_width + gap + back_width;
                let paired = choose && pane >= pair_width;
                let actions_h = if choose && !paired { 2 * button + body_gap } else { button };
                let header = touch.max(px(32.0 * font));
                // Use one body line only for short plain text with ample room.
                // Otherwise preserve the existing expanded reason budget.
                let short = message.is_ascii() && !message.bytes().any(|c| c.is_ascii_control()) &&
                    message.bytes().map(|c| if c == b' ' { 0.5 } else { 1.0 }).sum::<f64>()
                        * 16.0 * font * d <= inner as f64;
                let body = if short { line } else { reason_cap };
                let y = h - pad - actions_h;
                let text_y = y - body_gap - body;
                let title_y = text_y - body_gap - header;
                if title_y >= px(34.0) {
                    let (pick, home) = if paired {
                        // Long recovery labels are not stock's short Close/Retry
                        // chips. Reduce only their side padding if needed.
                        let inset = pad.min((pane - pair_width) / 2);
                        let (a, b) = (left + inset, left + pane - inset);
                        let split = b - back_width;
                        (Some(rect(a, y, split - gap, y + button)), rect(split, y, b, y + button))
                    } else if choose {
                        (Some(rect(l, y, r, y + button)), rect(l, y + button + body_gap, r, h - pad))
                    } else {
                        (None, rect(l, y, r, h - pad))
                    };
                    return Self { title: Some(rect(l, title_y, r, title_y + header)),
                        reason: rect(l, text_y, r, text_y + body), choose: pick, home: Some(home) };
                }
            }
        }

        if choose && w >= pick_width && h >= line + 2 * (gap + button) {
            let row = (h / 3).min(px(80.0)).min((h - line - 2 * gap) / 2).max(button);
            let end = (h - 2 * (gap + row)).min(reason_cap);
            let first = end + gap;
            let second = first + row + gap;
            return Self { title: None, reason: rect(0, 0, w, end), choose: Some(rect(0, first, w, first + row)),
                home: Some(rect(0, second, w, second + row)) };
        }
        if choose && w >= pick_width + gap + back_width && h >= line + gap + button {
            let end = (h - gap - button).min(reason_cap);
            let y = end + gap;
            let split = ((w - gap) / 2).clamp(pick_width, w - gap - back_width);
            return Self { title: None, reason: rect(0, 0, w, end), choose: Some(rect(0, y, split, y + button)),
                home: Some(rect(split + gap, y, w, y + button)) };
        }
        // Back is the escape, not a second long-label admission test. Prefer
        // a full-width target when height permits; on a short wide pane put
        // it beside the reason. Below 48dp, a visible Back is best effort,
        // never certified touch or glyph fit; Choose is not armed here.
        let visible = px(24.0);
        if w >= visible && h >= line + gap + button {
            let row = (h / 2).min(px(80.0)).min(h - line - gap).max(button);
            let end = (h - gap - row).min(reason_cap);
            return Self { title: None, reason: rect(0, 0, w, end), choose: None,
                home: Some(rect(0, end + gap, w, end + gap + row)) };
        }
        let horizontal = w >= 2 * visible + gap && h >= visible;
        let horizontal_target = w >= touch + visible + gap && h >= touch;
        let vertical_target = w >= touch && h >= touch + visible;
        if horizontal && (horizontal_target || !vertical_target) {
            let reason_width = if w >= 2 * touch + gap { touch } else { visible };
            let home_width = back_width.min(w - gap - reason_width);
            let left = w - home_width;
            return Self { title: None, reason: rect(0, 0, left - gap, h), choose: None,
                home: Some(rect(left, 0, w, h)) };
        }
        if w >= visible && h >= 2 * visible {
            let row = if h >= visible + touch { (h - visible).min(button) } else { h / 2 };
            return Self { title: None, reason: rect(0, 0, w, h - row), choose: None,
                home: Some(rect(0, h - row, w, h)) };
        }
        // Keep the exact reason even if the view cannot fit it; there's no
        // room for an on-screen escape; system Back does not require a button slot.
        Self { title: None, reason: rect(0, 0, w, h), choose: None, home: None }
    }

    pub(crate) fn in_direction(self, width: i32, direction: LayoutDirection) -> Self {
        let place = |r| physical(r, width, direction);
        Self { title: self.title.map(place), reason: place(self.reason), choose: self.choose.map(place), home: self.home.map(place) }
    }

    /// A pending read can belong to an external caller and have no system Back
    /// action. Keep the visible escape even where neither label can fit.
    pub(crate) fn notice(bounds: IRect, density: f32, font: f32, direction: LayoutDirection) -> (IRect, IRect) {
        let layout = Self::new(bounds, density, font, false, None);
        let (w, h) = (bounds.right.max(0), bounds.bottom.max(0));
        let (text, back) = if let Some(back) = layout.home {
            (layout.reason, back)
        } else if w > h {
            (IRect::new(0, 0, w / 2, h), IRect::new(w / 2, 0, w, h))
        } else {
            (IRect::new(0, 0, w, h / 2), IRect::new(0, h / 2, w, h))
        };
        (physical(text, w, direction), physical(back, w, direction))
    }
}

fn physical(r: IRect, width: i32, direction: LayoutDirection) -> IRect {
    if direction == LayoutDirection::RightToLeft {
        IRect::new(width - r.right, r.top, width - r.left, r.bottom)
    } else {
        r
    }
}
