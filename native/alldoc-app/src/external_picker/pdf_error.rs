//! Local geometry for a failed original-page preview. No raster or input ownership.
use native_ui::IRect;

#[derive(Clone, Copy)]
pub(super) struct ErrorSizing {
    density: f64,
    font: f64,
    extra_digits: u32,
}

impl ErrorSizing {
    pub fn new(density: f32, font_scale: f32, page_number: u32) -> Self {
        let valid = |v: f32| if v.is_finite() && v > 0.0 { f64::from(v) } else { 1.0 };
        Self { density: valid(density), font: valid(font_scale).max(1.0), extra_digits: page_number.max(1).ilog10() }
    }

    fn px(self, dp: f64) -> i64 {
        (dp * self.density).ceil().clamp(1.0, f64::from(i32::MAX)) as i64
    }

    // These are stock layout budgets, not a glyph measurement or a guarantee
    // of native wrapping, theme padding, or accessibility-focus behavior.
    fn button(self) -> i64 { self.px(48.0).max(self.px(24.0 * self.font + 16.0)) }
    pub(super) fn retry_height(self) -> i32 { self.button() as i32 }
    fn back(self) -> i64 { self.px(48.0).max(self.px(32.0 * self.font + 32.0)) }
    fn action(self) -> i64 { self.px(72.0 * self.font + 32.0) }
    fn retry(self) -> i64 { self.px((72.0 + 9.0 * f64::from(self.extra_digits)) * self.font + 32.0) }

    // Stock nativePageRetryPosition for an entirely visible fitted page.
    // A smaller page must use the separate action row, not a clipped button.
    pub fn page_corner(self, page: IRect) -> Option<IRect> {
        let (w, h) = (self.retry(), self.button());
        if !fits(page, w, h) { return None; }
        let margin = (8.0 * self.density).round() as i64;
        let right = i64::from(page.right) - margin.min((i64::from(page.right) - i64::from(page.left) - w) / 2);
        let top = i64::from(page.top) + margin.min((i64::from(page.bottom) - i64::from(page.top) - h) / 2);
        Some(IRect::new((right - w) as i32, top as i32, right as i32, (top + h) as i32))
    }

    pub fn fits_back(self, bounds: IRect) -> bool { fits(bounds, self.back(), self.button()) }
    pub fn fits_action(self, bounds: IRect) -> bool { fits(bounds, self.action(), self.button()) }
    pub fn fits_retry(self, bounds: IRect) -> bool { fits(bounds, self.retry(), self.button()) }
    pub fn fits_text(self, bounds: IRect, text: &str) -> bool {
        let width = i64::from(bounds.right) - i64::from(bounds.left);
        width > 0 && fits(bounds, 1, self.text_height(width, text.chars().count() as i64))
    }

    fn text_height(self, width: i64, chars: i64) -> i64 {
        let per_line = (width / self.px(10.0 * self.font)).max(1);
        self.px(24.0 * self.font).saturating_mul(1 + chars.saturating_sub(1) / per_line)
    }
}

fn fits(bounds: IRect, w: i64, h: i64) -> bool {
    i64::from(bounds.right) - i64::from(bounds.left) >= w
        && i64::from(bounds.bottom) - i64::from(bounds.top) >= h
}

pub(super) struct ErrorLayout<'a> {
    pub back: Option<IRect>,
    pub notice: Option<(IRect, &'a str)>,
    pub retry: Option<IRect>,
    pub pager: [Option<IRect>; 2],
}

impl<'a> ErrorLayout<'a> {
    pub(super) fn new(content: IRect, size: ErrorSizing, reason: &'a str, retry: bool, directions: [bool; 2]) -> Self {
        let w = (i64::from(content.right) - i64::from(content.left)).max(0);
        let h = (i64::from(content.bottom) - i64::from(content.top)).max(0);
        let cap = w.min(size.px(640.0_f64.max(320.0 * size.font)));
        let chars = reason.chars().count() as i64;
        // Reserve navigation first, so Back and Retry can share a row when a
        // vertical stack would strand the reader on this page. Never truncate
        // the full notice or shrink a target just to offer the pager.
        for reserve in [true, false] {
            if reserve && !directions.contains(&true) { continue; }
            let pager = if reserve { directions } else { [false; 2] };
            let fit = |width| Self::fit(content, (width, h), size, (reason, chars), retry, pager);
            if let Some(layout) = fit(cap).or_else(|| if w > cap { fit(w) } else { None }) {
                return layout;
            }
        }
        Self::tiny(content, (w, h), size, (reason, chars), retry, directions)
    }

    // Leave a gap above the pager. Narrow layouts can stack the enabled
    // directions; show neither if they cannot all fit.
    fn reserve_pager(content: IRect, (w, mut h): (i64, i64), size: ErrorSizing,
        directions: [bool; 2],
    ) -> Option<([Option<IRect>; 2], i64)> {
        let rect = place(content, w);
        let (row, gap) = (size.button(), size.px(8.0));
        let mut pager = [None; 2];
        if directions.contains(&true) {
            let width = size.action();
            if w >= 2 * width + gap {
                // Preserve the stock pair, including its disabled end-of-document control.
                if h < row + gap { return None; }
                pager = [Some(rect(0, h - row, width, row)), Some(rect(w - width, h - row, width, row))];
                h -= row + gap;
            } else {
                if w < width { return None; }
                // Reserve from the bottom: Previous precedes Next when both are reachable.
                for i in (0..2).rev() {
                    if directions[i] {
                        if h < row + gap { return None; }
                        pager[i] = Some(rect(if i == 0 { 0 } else { w - width }, h - row, width, row));
                        h -= row + gap;
                    }
                }
            }
        }
        Some((pager, h))
    }

    fn fit(content: IRect, extent: (i64, i64), size: ErrorSizing, (reason, chars): (&'a str, i64),
        retry: bool, directions: [bool; 2],
    ) -> Option<Self> {
        let (w, _) = extent;
        let (pager, h) = Self::reserve_pager(content, extent, size, directions)?;
        let rect = place(content, w);
        let (back, action, row, gap) = (size.back(), size.retry(), size.button(), size.px(8.0));
        let reason_h = size.text_height(w, chars);
        let pair = back + gap + action;
        let (back_slot, reason_slot, retry_slot) =
            if retry && w >= back.max(action) && h >= 2 * row + 2 * gap && h - 2 * row - 2 * gap >= reason_h {
                (rect(0, 0, back, row), rect(0, row + gap, w, reason_h),
                 Some(rect(0, row + 2 * gap + reason_h, action, row)))
            } else if retry && w >= pair && h >= row + gap && h - row - gap >= reason_h {
                // On a short wide window both actions can share one row.
                let y = reason_h + gap;
                (rect(0, y, back, row), rect(0, 0, w, reason_h),
                 Some(rect(w - action, y, action, row)))
            } else if retry && w >= pair + gap + size.px(96.0 * size.font) && h >= row {
                let middle = w - pair - gap;
                let middle_h = size.text_height(middle, chars);
                if h < middle_h { return None; }
                (rect(0, 0, back, row), rect(back + gap, 0, middle, middle_h),
                 Some(rect(w - action, 0, action, row)))
            } else if !retry && w >= back && h >= row + gap && h - row - gap >= reason_h {
                (rect(0, 0, back, row), rect(0, row + gap, w, reason_h), None)
            } else { return None };
        Some(Self { back: Some(back_slot), notice: Some((reason_slot, reason)), retry: retry_slot, pager })
    }

    /// No shrunken buttons. Prefer a genuine Back, then Retry if both fit.
    /// If the detail does not fit, use a truthful shorter stock notice.
    fn tiny(content: IRect, (w, h): (i64, i64), size: ErrorSizing, (reason, chars): (&'a str, i64),
        retry: bool, directions: [bool; 2],
    ) -> Self {
        let rect = place(content, w);
        let (back_width, retry_width, row, gap) = (size.back(), size.retry(), size.button(), size.px(8.0));
        let back = (h >= row && w >= back_width).then(|| rect(0, 0, back_width, row));
        let mut used = if back.is_some() { row } else { 0 };
        let retry = if retry && back.is_some() && w >= retry_width {
            if w >= back_width + gap + retry_width {
                Some(rect(w - retry_width, 0, retry_width, row))
            } else if h >= 2 * row + gap {
                used = 2 * row + gap;
                Some(rect(0, row + gap, retry_width, row))
            } else { None }
        } else { None };
        let y = if used > 0 { used + gap } else { 0 };
        let detail = size.text_height(w, chars);
        let short = "PDF error";
        let glyph = size.px(10.0 * size.font);
        let short_height = size.px(20.0 * size.font);
        let notice = if w > 0 && h >= y && h - y >= detail {
            Some((rect(0, y, w, detail), reason))
        } else if w >= glyph * short.len() as i64 && h >= y && h - y >= short_height {
            Some((rect(0, y, w, short_height), short))
        } else if back.is_none() && w >= 5 * glyph {
            // No control can name the failure. Allow “PDF” and “error” on
            // separate lines if the longer word and both lines fit.
            let wrapped = 2 * size.px(24.0 * size.font);
            (h >= wrapped).then(|| (rect(0, 0, w, wrapped), short))
        } else { None };
        // A long reason may already have collapsed to “PDF error”. Keep every
        // visible primary slot, but do not strand the reader if the pager fits below.
        let used = notice.map_or(used, |(r, _)| i64::from(r.bottom) - i64::from(content.top));
        let pager = Self::reserve_pager(content, (w, h), size, directions)
            .filter(|(_, remaining)| *remaining >= used)
            .map_or([None; 2], |(slots, _)| slots);
        Self { back, notice, retry, pager }
    }
}

fn place(content: IRect, width: i64) -> impl Fn(i64, i64, i64, i64) -> IRect {
    let left = i64::from(content.left)
        + ((i64::from(content.right) - i64::from(content.left)).max(0) - width) / 2;
    let top = i64::from(content.top);
    move |x, y, w, h| IRect::new((left + x) as i32, (top + y) as i32,
        (left + x + w) as i32, (top + y + h) as i32)
}

#[cfg(test)]
mod tests {
    use super::*;

    const REASON: &str = "Could not load page 2: Render failed.";

    #[test]
    fn page_corner_spends_inset_before_clipping_and_budgets_the_page_number() {
        let size = ErrorSizing::new(1.0, 2.0, i32::MAX as u32);
        let (w, h) = (size.retry() as i32, size.button() as i32);
        assert!(w > ErrorSizing::new(1.0, 2.0, 1).retry() as i32);
        for spare in [0, 1, 3, 15, 16, 99] {
            let page = IRect::new(7, 13, 7+w+spare, 13+h+spare);
            let inset = 8.min(spare/2);
            assert_eq!(size.page_corner(page), Some(IRect::new(page.right-inset-w, 13+inset,
                page.right-inset, 13+inset+h)));
        }
        assert_eq!(size.page_corner(IRect::new(0, 0, w-1, h)), None);
        assert_eq!(size.page_corner(IRect::new(0, 0, w, h-1)), None);
    }

    #[test]
    fn notice_only_wraps_between_words_without_clipping_or_hiding_detail() {
        for (density, font) in [(1.0, 1.0), (1.5, 1.0), (2.0, 1.25)] {
            let size = ErrorSizing::new(density, font, 2);
            let width = (5 * size.px(10.0 * size.font)) as i32;
            let height = (2 * size.px(24.0 * size.font)) as i32;
            let layout = |w, h| ErrorLayout::new(IRect::new(7, 11, 7 + w, 11 + h),
                size, REASON, true, [true; 2]);
            let panel = layout(width, height);
            assert_eq!(panel.notice, Some((IRect::new(7, 11, 7 + width, 11 + height), "PDF error")));
            assert!(panel.back.is_none() && panel.retry.is_none() && panel.pager == [None; 2]);
            assert!(layout(width - 1, height).notice.is_none());
            assert!(layout(width, height - 1).notice.is_none());
            let full_height = size.text_height(i64::from(width), REASON.len() as i64) as i32;
            assert_eq!(layout(width, full_height).notice.map(|(_, text)| text), Some(REASON));
        }
    }

    #[test]
    fn real_compact_windows_keep_full_targets_and_reason_without_intersection() {
        for (w, h, density, font, pager) in [
            (640, 160, 1.0, 1.0, true),
            (360, 320, 1.0, 1.0, true),
            (720, 216, 2.0, 1.0, false),
            (360, 320, 1.0, 2.0, true),
        ] {
            let size = ErrorSizing::new(density, font, 2);
            let layout = ErrorLayout::new(IRect::new(0, 0, w, h), size, REASON, true, [true; 2]);
            let [back, retry] = [layout.back.unwrap(), layout.retry.unwrap()];
            assert!(size.fits_back(back) && size.fits_retry(retry));
            assert_eq!(layout.pager.map(|r| r.is_some()), [pager; 2]);
            let [prev, next] = layout.pager;
            let (notice, msg) = layout.notice.unwrap();
            assert_eq!(msg, REASON);
            let boxes = [Some(back), Some(notice), Some(retry), prev, next];
            for (i, a) in boxes.into_iter().enumerate() {
                let Some(a) = a else { continue };
                assert!(0 <= a.left && a.left < a.right && a.right <= w);
                assert!(0 <= a.top && a.top < a.bottom && a.bottom <= h);
                for b in boxes[..i].iter().flatten() {
                    assert!(a.right <= b.left || b.right <= a.left || a.bottom <= b.top || b.bottom <= a.top);
                }
            }
        }
    }

    #[test]
    fn narrow_pager_spends_only_space_left_by_full_size_recovery_controls() {
        let size = ErrorSizing::new(1.0, 2.0, 12);
        let (width, row, gap) = (size.retry(), size.button(), size.px(8.0));
        let primary = 2 * (row + gap) + size.text_height(width, REASON.len() as i64);
        for directions in [[false, true], [true, false], [true, true]] {
            let rows = directions.iter().filter(|&&enabled| enabled).count() as i64;
            let height = primary + rows * (row + gap);
            for (h, fits) in [(height - 1, false), (height, true)] {
                let bounds = IRect::new(11, 17, 11 + width as i32, 17 + h as i32);
                let layout = ErrorLayout::new(bounds, size, REASON, true, directions);
                let (notice, label) = layout.notice.unwrap();
                assert_eq!(label, REASON);
                assert!(size.fits_text(notice, label) && size.fits_back(layout.back.unwrap()));
                let retry = layout.retry.unwrap();
                assert!(size.fits_retry(retry));
                let expected = if fits { directions } else { [false; 2] };
                assert_eq!(layout.pager.map(|p| p.is_some()), expected);
                let mut bottom = retry.bottom;
                for r in layout.pager.into_iter().flatten() {
                    assert!(r.top >= bottom + gap as i32 && size.fits_action(r));
                    assert!(bounds.left <= r.left && r.right <= bounds.right);
                    bottom = r.bottom;
                }
                if fits { assert_eq!(bottom, bounds.bottom); }
            }
        }
    }

    #[test]
    fn uncapped_retry_layout_keeps_the_production_reason_at_large_font() {
        let status = "Could not load page 2: Could not render the PDF page.";
        assert_eq!(status.len(), 53);
        let size = ErrorSizing::new(1.0, 2.0, 2);
        let at_cap = ErrorLayout::new(IRect::new(0, 0, 640, 160), size, status, true, [true; 2]);
        assert!(!at_cap.notice.is_some_and(|(_, text)| text == status));
        let wide = ErrorLayout::new(IRect::new(0, 0, 720, 160), size, status, true, [true; 2]);
        let (notice, text) = wide.notice.unwrap();
        let [back, retry] = [wide.back.unwrap(), wide.retry.unwrap()];
        assert_eq!(text, status);
        assert_eq!(notice, IRect::new(104, 0, 536, 144));
        assert!(back.right <= notice.left && notice.right <= retry.left);
        assert!(size.fits_back(back) && size.fits_retry(retry));
    }

    #[test]
    fn shortened_notice_keeps_every_pager_direction_that_fits_below_it() {
        let size = ErrorSizing::new(1.0, 1.0, 1);
        // Page errors can include a long provider reason. Its full accessible
        // name is independent of whether the available pager uses one or two rows.
        let reason = "Could not load page 1: the document provider could not read the requested page from the selected file.";
        for (width, directions, rows) in [(112, [false, true], 1), (112, [true, false], 1),
            (112, [true; 2], 2), (224, [false, true], 1), (224, [true; 2], 1)] {
            let primary = if width == 112 { 132 } else { 76 };
            let required = primary + rows * 56;
            for h in [required - 1, required] {
                let bounds = IRect::new(7, 11, 7 + width, 11 + h);
                let panel = ErrorLayout::new(bounds, size, reason, true, directions);
                let (notice, text) = panel.notice.unwrap();
                assert_eq!(text, "PDF error");
                assert_eq!(notice.bottom, bounds.top + primary);
                assert!(size.fits_retry(panel.retry.unwrap()) && size.fits_back(panel.back.unwrap()));
                let visible = if h < required { [false; 2] } else if width == 224 { [true; 2] } else { directions };
                assert_eq!(panel.pager.map(|p| p.is_some()), visible, "spare row below the short notice");
                for r in panel.pager.into_iter().flatten() {
                    assert!(r.top >= notice.bottom + 8 && r.bottom <= bounds.bottom);
                    assert!(r.left >= bounds.left && r.right <= bounds.right && size.fits_action(r));
                }
            }
        }
    }

    #[test]
    fn fallback_keeps_a_short_notice_if_readable_but_never_invents_controls() {
        let size = ErrorSizing::new(1.0, 1.0, 2);
        for (w, h, back, retry) in [
            (0, 200, false, false), (500, 0, false, false), (63, 48, false, false),
            (64, 47, false, false), (64, 48, true, false), (175, 48, true, false),
            (176, 48, true, true), (104, 103, true, false), (104, 104, true, true),
        ] {
            let layout = ErrorLayout::new(IRect::new(0, 0, w, h), size, REASON, true, [true; 2]);
            assert_eq!((layout.back.is_some(), layout.retry.is_some()), (back, retry));
            assert_eq!(layout.pager, [None; 2]);
        }
        let text_only = ErrorLayout::new(IRect::new(0, 0, 160, 20), size, REASON, true, [true; 2]);
        assert_eq!(text_only.notice, Some((IRect::new(0, 0, 160, 20), "PDF error")));
        assert!(text_only.back.is_none() && text_only.retry.is_none());
        let exhausted = ErrorLayout::new(IRect::new(0, 0, 640, 160), size, REASON, false, [true; 2]);
        assert!(exhausted.back.is_some() && exhausted.notice.is_some() && exhausted.retry.is_none());
    }
}
