//! Discrete original-page detail. Coordinates stay in app content; no edge-to-edge,
//! gesture, viewer rotation, or bitmap-upscaling policy is declared here.
use super::pdf_error::ErrorSizing;
use crate::{platform_contract::Ticket, reader::BaseTicket};
use native_ui::{IRect, dsl::{ActionId, Content, Node}, ui};
use smallthingz_native_ui::alldoc::pdf::{PageMetrics, RasterPlan, RasterSize, Region};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) struct ZoomSource {
    pub document: Ticket,
    pub base: BaseTicket,
    pub page: u32,
    pub epoch: u64,
    pub metrics: PageMetrics,
    pub base_size: RasterSize,
    pub base_bytes: u32,
    /// Actual physical extent of the ready ordinary fitted page, not its raster size.
    pub fit: (i32, i32),
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum ZoomControl { Enter, Fit, Left, Right, Up, Down }

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) struct ZoomPose {
    /// Origin on the integer 2× virtual page; None centers the visible region.
    origin: Option<[u32; 2]>,
}

impl ZoomPose {
    pub(super) const CENTER: Self = Self { origin: None };
}

/// Per axis: normalized position on the original page and in the reading area.
#[derive(Clone, Copy)]
pub(super) struct ZoomAnchor([(f64, f64); 2]);

#[derive(Clone, Copy, Debug, PartialEq)]
pub(super) struct ZoomPlan {
    pub region: Region,
    /// Exact bitmap destination within the clipped viewport, not app-root coordinates.
    pub destination: IRect,
    pub size: RasterSize,
    clip: IRect,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) struct ZoomLayout {
    root: IRect,
    clip: IRect,
    back: IRect,
    fit: IRect,
    status: IRect,
    pan: [IRect; 4],
    min_button: (i32, i32),
    // Nonzero only for a side-panel layout. Same caption budget as compact Fit.
    compact_text_px: i32,
}

impl ZoomLayout {
    /// Inputs must come from the current content frame and sampled resources.
    /// This is a conservative stock-label budget, not a native glyph or cutout measurement.
    pub(super) fn new(bounds: IRect, density: f32, font_scale: f32) -> Option<Self> {
        if bounds.left != 0 || bounds.top != 0 || bounds.right <= 0 || bounds.bottom <= 0
            || !density.is_finite() || density <= 0.0 || !font_scale.is_finite() || font_scale <= 0.0
        { return None; }
        let px = |dp: f64| (dp * f64::from(density)).ceil().clamp(1.0, f64::from(i32::MAX)) as i64;
        let font = f64::from(font_scale.max(1.0));
        let (w, h) = (i64::from(bounds.right), i64::from(bounds.bottom));
        let pad = px(8.0);
        let gap = px(8.0);
        let button_w = px(48.0).max(px(72.0 * font + 32.0));
        let button_h = px(48.0).max(px(24.0 * font + 16.0));
        let status_h = px(32.0 * font);
        let inner = w - 2 * pad;
        if inner < px(184.0 * font) || inner < 2 * button_w + gap { return None; }
        let cols = if inner >= 4 * button_w + 3 * gap { 4 } else { 2 };
        let rows = 4 / cols;
        let pan_top = h - pad - (rows * button_h + (rows - 1) * gap);
        let status_top = pad + button_h + gap;
        let clip_top = status_top + status_h + gap;
        let clip_bottom = pan_top - gap;
        let min_clip = px(96.0);
        let rect = |l, t, r, b| IRect::new(l as i32, t as i32, r as i32, b as i32);
        if clip_bottom - clip_top < min_clip {
            // On a short landscape screen put the four pan targets beside the
            // crop instead of shrinking either the controls or the detail image.
            let vgap = px(4.0);
            let header = button_h.max(status_h);
            let top = vgap + header + vgap;
            let bottom = h - vgap;
            let panel_w = 2 * button_w + gap;
            let panel = w - pad - panel_w;
            if w <= h || inner < 2 * button_w + 2 * gap + px(184.0 * font)
                || panel - gap - pad < min_clip || bottom - top < min_clip.max(2 * button_h + vgap)
            { return None; }
            let x = |col: i64| panel + col * (button_w + gap);
            return Some(Self {
                root: bounds,
                clip: rect(pad, top, panel - gap, bottom),
                back: rect(pad, vgap, pad + button_w, vgap + header),
                fit: rect(w - pad - button_w, vgap, w - pad, vgap + header),
                status: rect(pad + button_w + gap, vgap, w - pad - button_w - gap, vgap + header),
                pan: std::array::from_fn(|i| {
                    let l = x(i as i64 % 2);
                    let t = top + (i as i64 / 2) * (button_h + vgap);
                    rect(l, t, l + button_w, t + button_h)
                }),
                min_button: (button_w as i32, button_h as i32),
                compact_text_px: px(10.0 * font) as i32,
            });
        }
        let cell = |i: i64, count: i64, y: i64| {
            let available = inner - (count - 1) * gap;
            let x = pad + i * gap;
            rect(x + available * i / count, y, x + available * (i + 1) / count, y + button_h)
        };
        Some(Self {
            root: bounds, clip: rect(pad, clip_top, w - pad, clip_bottom),
            back: cell(0, 2, pad), fit: cell(1, 2, pad),
            status: rect(pad, status_top, w - pad, status_top + status_h),
            pan: std::array::from_fn(|i| {
                let i = i as i64;
                cell(i % cols, cols, pan_top + (i / cols) * (button_h + gap))
            }),
            min_button: (button_w as i32, button_h as i32),
            compact_text_px: 0,
        })
    }

    pub(super) fn clip(self) -> IRect { self.clip }

    pub(super) fn measure(self, source: ZoomSource, pose: ZoomPose) -> Option<ZoomPlan> {
        let [x, y] = self.window(source, pose)?;
        let region = Region {
            left: x.fraction(x.start), right: x.fraction(x.start + x.len),
            top: y.fraction(y.start), bottom: y.fraction(y.start + y.len),
            width: x.len, height: y.len,
        };
        // Not merely more pixels than a stretched fit: each native region axis
        // must contain strictly more samples than that crop of the admitted base.
        let base_crop = |full: u32, from: f32, to: f32| (f64::from(full) * f64::from(to - from)).ceil();
        if f64::from(x.len) <= base_crop(source.base_size.width(), region.left, region.right)
            || f64::from(y.len) <= base_crop(source.base_size.height(), region.top, region.bottom)
        { return None; }
        let size = RasterPlan::region(source.metrics, region).ok()?.size();
        if (size.width(), size.height()) != (x.len, y.len) { return None; }
        let (l, t) = (x.margin as i32, y.margin as i32);
        let destination = IRect::new(l, t, l + x.len as i32, t + y.len as i32);
        Some(ZoomPlan { region, destination, size, clip: self.clip })
    }

    pub(super) fn pan(self, source: ZoomSource, pose: ZoomPose, control: ZoomControl) -> Option<ZoomPose> {
        let axes = self.window(source, pose)?;
        let (axis, positive) = match control {
            ZoomControl::Left => (0, false), ZoomControl::Right => (0, true),
            ZoomControl::Up => (1, false), ZoomControl::Down => (1, true),
            _ => return None,
        };
        let a = axes[axis];
        let step = (a.len / 2).max(1);
        let next = if positive { a.start.saturating_add(step).min(a.full - a.len) }
            else { a.start.saturating_sub(step) };
        if next == a.start { return None; }
        let mut origin = [axes[0].start, axes[1].start];
        origin[axis] = next;
        let next = ZoomPose { origin: Some(origin) };
        self.measure(source, next)?;
        Some(next)
    }

    /// Stock's vertical reader checkpoints the visible page at half the reading
    /// width and one third of the reading height, clamped to the page itself.
    pub(super) fn anchor(self, source: ZoomSource, pose: ZoomPose) -> Option<ZoomAnchor> {
        let axes = self.window(source, pose)?;
        let save = |a: Axis, clip: i32, divisor: f64| {
            let at = (f64::from(clip) / divisor)
                .clamp(f64::from(a.margin), f64::from(a.margin + a.len));
            ((f64::from(a.start) + at - f64::from(a.margin)) / f64::from(a.full),
                at / f64::from(clip))
        };
        Some(ZoomAnchor([
            save(axes[0], self.clip.right - self.clip.left, 2.0),
            save(axes[1], self.clip.bottom - self.clip.top, 3.0),
        ]))
    }

    pub(super) fn restore(self, source: ZoomSource, anchor: ZoomAnchor) -> Option<ZoomPose> {
        let axes = self.window(source, ZoomPose::CENTER)?;
        let start = |i: usize, clip: i32| {
            let a = axes[i];
            let (on_page, in_view) = anchor.0[i];
            (on_page * f64::from(a.full) - in_view * f64::from(clip) + f64::from(a.margin))
                .round().clamp(0.0, f64::from(a.full - a.len)) as u32
        };
        Some(ZoomPose { origin: Some([
            start(0, self.clip.right - self.clip.left), start(1, self.clip.bottom - self.clip.top),
        ]) })
    }

    fn window(self, source: ZoomSource, pose: ZoomPose) -> Option<[Axis; 2]> {
        let dimensions = [
            (source.fit.0, self.clip.right - self.clip.left),
            (source.fit.1, self.clip.bottom - self.clip.top),
        ];
        Some([
            Axis::new(dimensions[0], pose.origin.map(|o| o[0]))?,
            Axis::new(dimensions[1], pose.origin.map(|o| o[1]))?,
        ])
    }

    // Stock places Retry at the upper right of the visible page and spends margin
    // before clipping the target. A very thin tile cannot contain a usable button;
    // in that case use the vacated pan row, never the neighboring page or header.
    fn retry_bounds(self, plan: ZoomPlan, size: ErrorSizing) -> IRect {
        let tile = plan.destination;
        let visible = IRect::new(self.clip.left + tile.left, self.clip.top + tile.top,
            self.clip.left + tile.right, self.clip.top + tile.bottom);
        if let Some(corner) = size.page_corner(visible) { return corner; }
        let right = self.pan[3].right;
        IRect::new(right - self.min_button.0.saturating_mul(2), self.pan[0].top, right, self.pan[0].bottom)
    }

    pub(super) fn with_node<'a, I: 'a, R>(
        self, back: ActionId, actions: ZoomActions, stage: ZoomStage<'a, I>,
        image_node: impl FnOnce(IRect, &'a I) -> Node<'a>, submit: impl FnOnce(&Node<'_>) -> R,
    ) -> R {
        let retry = match &stage {
            ZoomStage::Retry { page, plan, action, scales: (density, font) } if plan.fits(self) => {
                let size = ErrorSizing::new(*density, *font, page.saturating_add(1));
                Some((self.retry_bounds(*plan, size), format!("Retry page {}", u64::from(*page) + 1), *action))
            }
            _ => None,
        };
        let page_label;
        const FAILURE: &str = "Detail unavailable";
        let (detail, ordinary_status, can_pan) = match stage {
            ZoomStage::Loading => (None, Some("Rendering detail…"), false),
            ZoomStage::Failed | ZoomStage::Retry { .. } => (None, None, false),
            ZoomStage::Displayed { page, plan, image, update: ZoomUpdate::Idle } if plan.fits(self) => {
                page_label = format!("Page {} · 2×", u64::from(page) + 1);
                (Some(image_node(plan.destination, image)), Some(page_label.as_str()), true)
            }
            // The sole worker may hold a new candidate only after the old crop
            // was withdrawn. Even a supplied old crop is not mounted here.
            ZoomStage::Displayed { update: ZoomUpdate::Loading, .. } => (None, Some("Rendering detail…"), false),
            ZoomStage::Displayed { .. } => (None, None, false),
        };
        let pan = |i: usize, label| {
            let id = actions.pan[i].filter(|_| can_pan);
            ui!(button(self.pan[i], None, label, id.unwrap_or(ActionId(0)), id.is_some()))
        };
        // A changed child count makes Android remount the entire panel, including
        // an unrelated focused Back or Fit button. Retain two distinct native slots:
        // Retry never reuses a Pan listener, and a dormant subtree is invisible.
        const EMPTY: IRect = IRect::new(0, 0, 0, 0);
        let pans = [pan(0, "Pan left"), pan(1, "Pan right"), pan(2, "Pan up"), pan(3, "Pan down")];
        let (slot, name, action) = retry.as_ref().map_or((EMPTY, "Retry page", ActionId(0)),
            |(slot, name, action)| (*slot, name.as_str(), *action));
        let button = ui!(button(IRect::new(0, 0, slot.right-slot.left, slot.bottom-slot.top),
            None, name, action, retry.is_some()));
        // A pan changes its caption twice. Keep those updates quiet, but expose a
        // failed detail as a polite status without replacing Back, Fit or Retry
        // just to switch between Android's distinct text and live-region kinds.
        #[cfg(feature = "managed-document-editor")]
        let caption = ui!(text(if ordinary_status.is_some() { self.status } else { EMPTY },
            None, ordinary_status.unwrap_or("")));
        #[cfg(not(feature = "managed-document-editor"))]
        let caption = ui!(text(self.status, None, ordinary_status.unwrap_or(FAILURE)));
        #[cfg(feature = "managed-document-editor")]
        let failure = Node { bounds: IRect::new(0, 0, self.status.right - self.status.left,
                self.status.bottom - self.status.top), background: None,
            content: Content::AndroidPoliteStatus { text: if ordinary_status.is_none() { FAILURE } else { "" } } };
        let children = [
            ui!(button(self.back, None, "Back", back, true)),
            ui!(button(self.fit, None, "Fit page", actions.fit, true)),
            caption,
            ui!(frame(self.clip, None, detail.as_slice())),
            Node { bounds: slot, background: None,
                content: Content::PassThroughFrame { children: std::slice::from_ref(&button) } },
            Node { bounds: if retry.is_some() { EMPTY } else { self.root }, background: None,
                content: Content::PassThroughFrame { children: &pans } },
            #[cfg(feature = "managed-document-editor")]
            Node { bounds: if ordinary_status.is_none() { self.status } else { EMPTY }, background: None,
                content: Content::PassThroughFrame { children: std::slice::from_ref(&failure) } },
        ];
        submit(&ui!(frame(self.root, None, &children)))
    }
}

#[derive(Clone, Copy)]
struct Axis { full: u32, len: u32, start: u32, margin: u32 }

impl Axis {
    fn new((fit, clip): (i32, i32), origin: Option<u32>) -> Option<Self> {
        let full = u32::try_from(fit).ok()?.checked_mul(2)?;
        let clip = u32::try_from(clip).ok()?;
        let len = full.min(clip);
        if len == 0 { return None; }
        let spare = full - len;
        Some(Self { full, len, start: origin.unwrap_or(spare / 2).min(spare), margin: (clip - len) / 2 })
    }

    fn fraction(self, px: u32) -> f32 { (f64::from(px) / f64::from(self.full)) as f32 }
}

impl ZoomPlan {
    fn fits(self, layout: ZoomLayout) -> bool {
        let local = IRect::new(0, 0, layout.clip.right - layout.clip.left, layout.clip.bottom - layout.clip.top);
        self.clip == layout.clip && inside(local, self.destination)
            && (self.size.width(), self.size.height()) == (self.region.width, self.region.height)
            && (self.destination.right - self.destination.left, self.destination.bottom - self.destination.top)
                == (self.size.width() as i32, self.size.height() as i32)
    }
}

#[derive(Clone, Copy)]
pub(super) struct ZoomActions {
    pub fit: ActionId,
    /// Left, Right, Up, Down; no owner offer means the stock button is disabled.
    pub pan: [Option<ActionId>; 4],
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum ZoomUpdate { Idle, Loading, Failed }

/// A Displayed pair must be authenticated by Flow against the installed region
/// receipt, active source/layout/pose and actual output size before it is passed.
pub(super) enum ZoomStage<'a, I> {
    Loading,
    Retry { page: u32, plan: ZoomPlan, action: ActionId, scales: (f32, f32) },
    Failed,
    Displayed { page: u32, plan: ZoomPlan, image: &'a I, update: ZoomUpdate },
}

fn inside(outer: IRect, inner: IRect) -> bool {
    outer.left <= inner.left && inner.left < inner.right && inner.right <= outer.right
        && outer.top <= inner.top && inner.top < inner.bottom && inner.bottom <= outer.bottom
}

fn overlap(a: IRect, b: IRect) -> bool {
    a.left.max(b.left) < a.right.min(b.right) && a.top.max(b.top) < a.bottom.min(b.bottom)
}

/// A declaration-local offer, bound to the actual stock header geometry and
/// font-scaled target budget. Flow also owns the Ready source and action epoch.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) struct FitEntry {
    root: IRect,
    minimum: (i32, i32),
    slot: IRect,
    header: [IRect; 3],
    compact_text_px: i32,
    back_right: i32,
    caption_right: i32,
    extra: i32,
}

impl FitEntry {
    fn adjusted(self) -> [IRect; 3] {
        let [mut back, mut scope, mut status] = self.header;
        if self.caption_right < scope.right {
            scope.right = self.caption_right;
            status.right = self.caption_right;
        }
        back.right = self.back_right;
        back.bottom += self.extra;
        scope.top += self.extra;
        scope.bottom += self.extra;
        status.top += self.extra;
        [back, scope, status]
    }
}

pub(super) fn fit_entry(root: &Node<'_>, layout: ZoomLayout) -> Option<FitEntry> {
    if root.bounds != layout.root { return None; }
    measure_fit_entry(root, layout.min_button, layout.compact_text_px)
}

fn measure_fit_entry(root: &Node<'_>, minimum: (i32, i32), compact_text_px: i32) -> Option<FitEntry> {
    let stock = stock_fit_children(root)?;
    let [back, scope, status, body, previous, next] = stock;
    let header = [back.bounds, scope.bounds, status.bounds];
    if !header.into_iter().all(|r| inside(root.bounds, r))
        || !matches!(back.content, Content::Button { label: "Back", enabled: true, .. })
        || fit_status(status) != Some("")
    { return None; }
    let (w, h) = minimum;
    let left_inset = back.bounds.left.checked_sub(root.bounds.left)?;
    let right = root.bounds.right.checked_sub(left_inset)?;
    let bottom = back.bounds.top.checked_add(h)?;
    let extra = bottom.checked_sub(back.bounds.bottom)?.max(0);
    let right = if extra > 0 { right.min(scope.bounds.right) } else { right };
    let slot = IRect::new(right.checked_sub(w)?, back.bounds.top, right, bottom);
    if !inside(root.bounds, slot) { return None; }
    let mut entry = FitEntry { root: root.bounds, minimum, slot, header, compact_text_px,
        back_right: back.bounds.right, caption_right: scope.bounds.right, extra };
    if slot.left < back.bounds.right {
        // Split-screen: the ordinary Back button reserves up to 176dp even when
        // both labels fit in the stock pager columns. Mirror those columns in
        // the header; leave the caption, fitted page and paging actions in place.
        let (p, n) = (previous.bounds, next.bounds);
        if !inside(root.bounds, p) || !inside(root.bounds, n)
            || (p.left, n.right) != (back.bounds.left, right)
            || (p.top, p.bottom) != (n.top, n.bottom) || p.right >= n.left
            || p.right - p.left < w || n.right - n.left < w
        { return None; }
        entry.back_right = p.right;
        entry.slot.left = n.left;
    } else if extra == 0 {
        if entry_free(root, slot) { return Some(entry); }
        // The compact header puts the pager where the roomy zoom entry used to
        // be. Borrow only surplus caption width, never the bitmap or a control.
        let [b, c, t] = header;
        let Content::Text { text } = scope.content else { return None; };
        let gap = c.left.checked_sub(b.right)?;
        if compact_text_px <= 0 || gap <= 0 || c.top != b.top || c.bottom != t.top
            || t.bottom != b.bottom || (c.left, c.right) != (t.left, t.right)
        { return None; }
        let slot = IRect::new(c.right.checked_sub(w)?, b.top, c.right, bottom);
        let caption_right = slot.left.checked_sub(gap)?;
        let chars = i64::try_from(text.chars().count()).ok()?;
        if i64::from(caption_right) - i64::from(c.left) < chars.checked_mul(i64::from(compact_text_px))?
            || [body, previous, next, back].iter().any(|n| overlap(n.bounds, slot))
        { return None; }
        return Some(FitEntry { slot, caption_right, ..entry });
    }

    // The only admitted extension spends existing, empty status height. No
    // movement into the top gutter, no label truncation, no change to body/pager.
    let [b, c, t] = header;
    if b.bottom != c.top || c.bottom != t.top || c.left != t.left || c.right != t.right
        || b.left != c.left || b.right > c.right
        || status.background.is_some() || t.top.checked_add(extra)? > t.bottom || t.bottom > body.bounds.top
    { return None; }
    let untouched = [body.bounds, previous.bounds, next.bounds];
    if !untouched.into_iter().all(|r| inside(root.bounds, r)) { return None; }
    let [back, scope, status] = entry.adjusted();
    let changed = [back, scope, status, entry.slot];
    if changed.iter().enumerate().any(|(i, &r)|
        changed[..i].iter().any(|&other| overlap(r, other))
            || untouched.iter().any(|&other| overlap(r, other)))
    { return None; }
    Some(entry)
}

fn entry_free(root: &Node<'_>, slot: IRect) -> bool {
    inside(root.bounds, slot)
        && matches!(&root.content, Content::Frame { children } if children.iter().all(|n| !overlap(n.bounds, slot)))
}

fn fit_status<'a>(node: &Node<'a>) -> Option<&'a str> {
    match node.content {
        Content::Text { text } => Some(text),
        #[cfg(feature = "managed-document-editor")]
        Content::AndroidPoliteStatus { text } => Some(text),
        _ => None,
    }
}

fn stock_fit_children<'a>(root: &Node<'a>) -> Option<&'a [Node<'a>; 6]> {
    let Content::Frame { children } = &root.content else { return None; };
    let stock: &[Node<'a>; 6] = (*children).try_into().ok()?;
    let [back, scope, status, body, previous, next] = stock;
    (matches!(back.content, Content::Button { label: "Back", .. })
        && matches!(scope.content, Content::Text { .. })
        && fit_status(status).is_some()
        && matches!(body.content, Content::Frame { .. })
        && matches!(previous.content, Content::Button { .. })
        && matches!(next.content, Content::Button { .. })).then_some(stock)
}

fn borrow_stock_fit<'a>(node: &Node<'a>) -> Node<'a> {
    let content = match node.content {
        Content::Frame { children } => Content::Frame { children },
        Content::Text { text } => Content::Text { text },
        #[cfg(feature = "managed-document-editor")]
        Content::AndroidPoliteStatus { text } => Content::AndroidPoliteStatus { text },
        Content::Button { label_layout, label, action, enabled } =>
            Content::Button { label_layout, label, action, enabled },
        _ => unreachable!("canonical stock Fit declarations were checked"),
    };
    Node { bounds: node.bounds, background: node.background, content }
}

/// Use this from the first opt-in ordinary Fit presentation, including None
/// offers. Only an offer computed by fit_entry on this very root is eligible.
/// Neither a new Fit/zoom visit nor a failed native bind promises focus retention.
pub(super) fn with_stable_fit_zoom_node<R>(
    root: &Node<'_>, offer: Option<(FitEntry, ActionId)>, submit: impl FnOnce(&Node<'_>) -> R,
) -> R {
    let Some([back, scope, status, body, previous, next]) = stock_fit_children(root) else { return submit(root); };
    let offer = offer.filter(|&(entry, action)| action != ActionId(0) && entry.root == root.bounds
        && measure_fit_entry(root, entry.minimum, entry.compact_text_px) == Some(entry));
    let [mut back, mut scope, mut status] = [borrow_stock_fit(back), borrow_stock_fit(scope), borrow_stock_fit(status)];
    const EMPTY: IRect = IRect::new(0, 0, 0, 0);
    let (slot, id) = if let Some((entry, id)) = offer {
        let [b, c, t] = entry.adjusted();
        back.bounds = b;
        scope.bounds = c;
        status.bounds = t;
        (entry.slot, id)
    } else { (EMPTY, ActionId(0)) };
    let button = ui!(button(IRect::new(0, 0, slot.right - slot.left, slot.bottom - slot.top), None,
        "Zoom in", id, offer.is_some()));
    // A zero-sized PassThroughFrame mounts and rebinds INVISIBLE on Core
    // 54ec6a66, excludes descendants from focus, and cancels pending subtree
    // input. The dormant stock child is also disabled with no owner action.
    let entry = Node {
        bounds: slot, background: None,
        content: Content::PassThroughFrame { children: std::slice::from_ref(&button) },
    };
    let children = [back, entry, scope, status, borrow_stock_fit(body), borrow_stock_fit(previous), borrow_stock_fit(next)];
    submit(&ui!(frame(root.bounds, root.background, &children)))
}

/// Historical geometry test seam from the standalone 939afc source.
#[cfg(test)]
fn with_fit_zoom_node<R>(
    root: &Node<'_>, slot: IRect, action: ActionId, submit: impl FnOnce(&Node<'_>) -> R,
) -> R {
    let Content::Frame { children } = &root.content else { return submit(root); };
    if !entry_free(root, slot) { return submit(root); }
    let children = [
        Node { bounds: root.bounds, background: root.background, content: Content::Frame { children: *children } },
        ui!(button(slot, None, "Zoom in", action, true)),
    ];
    submit(&ui!(frame(root.bounds, None, &children)))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{platform_contract::{Command, ContentUri, PlatformOwner}, reader::{ReaderRasters, RenderScope}};
    use smallthingz_native_ui::alldoc::{ReaderAction, ReaderActions, ReaderLayout, ReaderPaging, ReaderPalette, ReaderText};

    fn source(fit: (i32, i32), base_width: u32) -> ZoomSource {
        let mut owner = PlatformOwner::new().unwrap();
        let uri = ContentUri::parse("content://test/document/pdf").unwrap();
        let effect = owner.request(Command::OpenRead(uri)).unwrap();
        let (document, _) = owner.dispatch(effect).unwrap();
        let scope = RenderScope { document: 1, lease: 2, generation: 3 };
        let base = ReaderRasters::open(scope, 0).begin_base(0).unwrap();
        let metrics = PageMetrics::new(600, 800).unwrap();
        let base_size = RasterPlan::whole(metrics, base_width).unwrap().size();
        ZoomSource { document, base, page: 0, epoch: 3, metrics, base_size,
            base_bytes: (base_size.pixel_count() * 4) as u32, fit }
    }

    #[test]
    fn resized_detail_follows_the_visible_reading_point_not_the_old_crop_origin() {
        let bounds = IRect::new(0, 0, 1144, 1092);
        let before = ZoomLayout::new(bounds, 2.0, 1.0).unwrap();
        let after = ZoomLayout::new(bounds, 2.0, 1.5).unwrap();
        let source = source((450, 600), 450);
        for pose in [ZoomPose::CENTER,
            before.pan(source, ZoomPose::CENTER, ZoomControl::Up).unwrap(),
            before.pan(source, ZoomPose::CENTER, ZoomControl::Down).unwrap()] {
            let p = after.measure(source, after.restore(source, before.anchor(source, pose).unwrap()).unwrap()).unwrap();
            let old = before.measure(source, pose).unwrap();
            // On this page the vertical reading area is entirely on the 2× raster.
            let anchor = |p: ZoomPlan| p.region.top * 1200.0 + p.region.height as f32 / 3.0;
            assert!((anchor(p) - anchor(old)).abs() <= 0.51);
            assert!(p.region.height < old.region.height);
            assert_eq!((p.region.left, p.region.right), (0.0, 1.0));
        }
    }

    #[test]
    fn replacing_the_fitted_size_scales_the_page_point_not_the_old_pixel_origin() {
        let old = ZoomLayout::new(IRect::new(0,0,1144,1092), 2.0, 1.0).unwrap();
        let new = ZoomLayout::new(IRect::new(0,0,1144,1292), 2.0, 1.0).unwrap();
        let before = source((450,600), 450);
        let after = source((600,800), 600);
        let down = old.pan(before, ZoomPose::CENTER, ZoomControl::Down).unwrap();
        let anchor = old.anchor(before, down).unwrap();
        let plan = new.measure(after, new.restore(after, anchor).unwrap()).unwrap();
        // Authored 600x800 guide: (0.5, 0.58) on the page was under the
        // stock reading point. Restore it into the 1112x956 viewport.
        assert_eq!((plan.region.width, plan.region.height), (1112,956));
        assert_eq!((plan.region.left * 1200.0).round(), 44.0);
        assert_eq!((plan.region.top * 1600.0).round(), 609.0);
    }

    #[test]
    fn growing_the_reading_area_clamps_to_the_document_edges() {
        let bounds = IRect::new(0, 0, 1144, 1092);
        let wide = ZoomLayout::new(bounds, 2.0, 1.0).unwrap();
        let short = ZoomLayout::new(bounds, 2.0, 1.5).unwrap();
        let source = source((450, 600), 450);
        for (origin, first) in [([0,0], true), ([0,u32::MAX], false)] {
            let pose = wide.restore(source, short.anchor(source, ZoomPose { origin: Some(origin) }).unwrap()).unwrap();
            let p = wide.measure(source, pose).unwrap();
            if first { assert_eq!(p.region.top, 0.0); } else { assert_eq!(p.region.bottom, 1.0); }
        }
    }

    #[test]
    fn office_center_is_native_detail_and_pan_requests_only_changed_clamped_regions() {
        let layout = ZoomLayout::new(IRect::new(0, 0, 1144, 1092), 2.0, 1.0).unwrap();
        let source = source((450, 600), 450);
        let plan = layout.measure(source, ZoomPose::CENTER).unwrap();
        assert_eq!(layout.clip(), IRect::new(16, 208, 1128, 964));
        assert_eq!(plan.destination, IRect::new(106, 0, 1006, 756));
        assert_eq!((plan.size.width(), plan.size.height()), (900, 756));
        assert_eq!(plan.region, Region { left: 0.0, top: 222.0 / 1200.0,
            right: 1.0, bottom: 978.0 / 1200.0, width: 900, height: 756 });
        assert!(layout.pan(source, ZoomPose::CENTER, ZoomControl::Left).is_none());
        assert!(layout.pan(source, ZoomPose::CENTER, ZoomControl::Right).is_none());
        let top = layout.pan(source, ZoomPose::CENTER, ZoomControl::Up).unwrap();
        let bottom = layout.pan(source, ZoomPose::CENTER, ZoomControl::Down).unwrap();
        assert_eq!(layout.measure(source, top).unwrap().region.top, 0.0);
        assert_eq!(layout.measure(source, bottom).unwrap().region.bottom, 1.0);
        assert!(layout.pan(source, top, ZoomControl::Up).is_none());
        assert!(layout.pan(source, bottom, ZoomControl::Down).is_none());
    }

    #[test]
    fn unmeasured_or_undersized_controls_and_non_native_detail_abstain() {
        for (w, h, d, font) in [(164, 500, 1.0, 1.0), (360, 220, 1.0, 1.0),
            (360, 640, -1.0, 1.0), (360, 640, 1.0, f32::NAN), (360, 640, 1.0, 2.0)] {
            assert!(ZoomLayout::new(IRect::new(0, 0, w, h), d, font).is_none());
        }
        let norm = ZoomLayout::new(IRect::new(0, 0, 360, 640), 1.0, 1.0).unwrap();
        assert!(norm.measure(source((180, 240), 400), ZoomPose::CENTER).is_none());
        let huge = ZoomLayout::new(IRect::new(0, 0, 9200, 6400), 1.0, 1.0).unwrap();
        assert!(huge.measure(source((4500, 6000), 450), ZoomPose::CENTER).is_none());
        let fractional = ZoomLayout::new(IRect::new(0, 0, 510, 960), 1.3, 1.0).unwrap();
        let min = (48.0_f32 * 1.3).ceil() as i32;
        for slot in [fractional.back, fractional.fit].into_iter().chain(fractional.pan) {
            assert!(inside(fractional.root, slot) && !overlap(fractional.clip(), slot));
            assert!(slot.right - slot.left >= min && slot.bottom - slot.top >= min);
        }
    }

    #[test]
    fn compact_detail_keeps_pan_outside_the_page_and_retry_on_its_crop_when_it_fits() {
        for (w, h, d) in [(640, 160, 1.0), (1280, 320, 2.0)] {
            let root = IRect::new(0, 0, w, h);
            let l = ZoomLayout::new(root, d, 1.0).expect("compact detail");
            let slots = [l.back, l.fit, l.status, l.clip, l.pan[0], l.pan[1], l.pan[2], l.pan[3]];
            for (i, &slot) in slots.iter().enumerate() {
                assert!(inside(root, slot) && !slots[..i].iter().any(|&other| overlap(slot, other)));
            }
            for slot in [l.back, l.fit].into_iter().chain(l.pan) {
                assert!(slot.right - slot.left >= l.min_button.0 && slot.bottom - slot.top >= l.min_button.1);
            }
            assert!(l.clip.bottom - l.clip.top >= (96.0 * d) as i32);
            let plan = l.measure(source(((78.0*d) as i32, (104.0*d) as i32), (78.0*d) as u32),
                ZoomPose::CENTER).unwrap();
            let r = plan.destination;
            let visible = IRect::new(l.clip.left + r.left, l.clip.top + r.top,
                l.clip.left + r.right, l.clip.top + r.bottom);
            let size = ErrorSizing::new(d, 1.0, 1);
            let corner = size.page_corner(visible).expect("page 1 label fits in the crop");
            assert_eq!(l.retry_bounds(plan, size), corner);
            // A longer caption on the same tile still needs the separate pan row.
            let longer = ErrorSizing::new(d, 1.0, u32::MAX);
            assert!(longer.page_corner(visible).is_none());
            let fallback = l.retry_bounds(plan, longer);
            assert!(inside(root, fallback) && !overlap(l.clip, fallback));
        }
        assert!(ZoomLayout::new(IRect::new(0, 0, 640, 150), 1.0, 1.0).is_none());
    }

    #[test]
    fn compact_fit_entry_rechecks_caption_and_never_moves_the_pager_or_page() {
        let fit = ReaderLayout::for_pdf(640, 160, 1.0, 1.0, 3);
        let zoom = ZoomLayout::new(IRect::new(0, 0, 640, 160), 1.0, 1.0).unwrap();
        let actions = ReaderActions { back: ReaderAction { label: "Back", action: 9, enabled: true },
            paging: Some(ReaderPaging { previous: ReaderAction { label: "Previous", action: 10, enabled: false },
                next: ReaderAction { label: "Next", action: 11, enabled: true } }) };
        let mut saved = None;
        for (title, ok) in [("PDF · Page 1 of 3", true), ("PDF · Page 1000000000 of 2000000000", false)] {
            fit.with_body_node(ReaderText { scope: title, status: "", body: "" }, actions, ReaderPalette::Inherit,
                |bounds, _| ui!(frame(bounds, None) {}), |root| {
                    let entry = fit_entry(root, zoom);
                    assert_eq!(entry.is_some(), ok);
                    if ok { saved = entry; }
                    with_stable_fit_zoom_node(root, saved.map(|e| (e, ActionId(55))), |node| {
                        let Content::Frame { children: old } = root.content else { panic!() };
                        let Content::Frame { children: new } = node.content else { panic!() };
                        let [_, offer, caption, _, body, previous, next] = new else { panic!() };
                        assert_eq!((body.bounds, previous.bounds, next.bounds), (old[3].bounds, old[4].bounds, old[5].bounds));
                        if ok {
                            assert!(inside(root.bounds, offer.bounds) && caption.bounds.right < offer.bounds.left);
                            assert!(caption.bounds.right - caption.bounds.left >= (title.chars().count()*10) as i32);
                        } else {
                            assert_eq!(offer.bounds, IRect::new(0,0,0,0));
                            assert_eq!(caption.bounds, old[1].bounds);
                        }
                    });
                });
        }
    }

    #[test]
    fn fit_entry_uses_unoccupied_stock_header_without_moving_the_fitted_body() {
        let back = ReaderAction { label: "Back", action: 9, enabled: true };
        let pager = ReaderPaging {
            previous: ReaderAction { label: "Previous", action: 10, enabled: false },
            next: ReaderAction { label: "Next", action: 11, enabled: true },
        };
        for (w, expected) in [(360, true), (240, false)] {
            let fit = ReaderLayout::new(w, 640, 1.0);
            let zoom = ZoomLayout::new(IRect::new(0, 0, w, 640), 1.0, 1.0).unwrap();
            fit.with_body_node(ReaderText { scope: "PDF", status: "", body: "" },
                ReaderActions { back, paging: Some(pager) }, ReaderPalette::Inherit,
                |bounds, _| ui!(frame(bounds, None) {}), |root| {
                    let slot = fit_entry(root, zoom);
                    assert_eq!(slot.is_some(), expected);
                    let Some(slot) = slot else { return; };
                    let Content::Frame { children: original } = &root.content else { panic!("stock frame"); };
                    with_fit_zoom_node(root, slot.slot, ActionId(55), |node| {
                        let Content::Frame { children: wrapped } = &node.content else { panic!("entry frame"); };
                        let Content::Frame { children: retained } = &wrapped[0].content else { panic!("stock retained"); };
                        assert!(std::ptr::eq(*original, *retained));
                        assert_eq!(wrapped[0].bounds, root.bounds);
                        assert!(original.iter().all(|n| !overlap(n.bounds, wrapped[1].bounds)));
                        assert!(matches!(wrapped[1].content,
                            Content::Button { label: "Zoom in", action: ActionId(55), enabled: true, .. }));
                    });
                });
        }
    }

    #[test]
    fn same_fit_threshold_keeps_canonical_stock_slots_and_collapses_only_entry() {
        let actions = ReaderActions {
            back: ReaderAction { label: "Back", action: 9, enabled: true },
            paging: Some(ReaderPaging {
                previous: ReaderAction { label: "Previous", action: 10, enabled: false },
                next: ReaderAction { label: "Next", action: 11, enabled: true },
            }),
        };
        // The fitted page stays 210x280 as the stock pager columns cross the
        // two-target threshold. Also cross the width where Back needs no change.
        for (w, offered, shared) in [(247, false, false), (248, true, true),
            (311, true, true), (312, true, false), (247, false, false)] {
            let fit = ReaderLayout::new(w, 526, 1.0);
            assert_eq!(fit.body_size(), (w - 32, 280));
            let page = smallthingz_native_ui::alldoc::aspect_fit((600, 800), fit.body_size()).unwrap();
            assert_eq!((page.right - page.left, page.bottom - page.top), (210, 280));
            let painted_fit = [ui!(frame(page, None) {})];
            let zoom = ZoomLayout::new(IRect::new(0, 0, w, 526), 1.0, 1.0).unwrap();
            fit.with_body_node(ReaderText { scope: "PDF", status: "", body: "" }, actions,
                ReaderPalette::Inherit, |bounds, _| ui!(frame(bounds, None, &painted_fit)), |root| {
                    let stock = stock_fit_children(root).unwrap();
                    let offer = fit_entry(root, zoom).map(|slot| (slot, ActionId(55)));
                    assert_eq!(offer.is_some(), offered);
                    with_stable_fit_zoom_node(root, offer, |node| {
                        let Content::Frame { children } = &node.content else { panic!("canonical root"); };
                        assert_eq!(children.len(), 7);
                        assert_eq!((node.bounds, node.background), (root.bounds, root.background));
                        for (index, original) in [0, 2, 3, 4, 5, 6].into_iter().zip(stock) {
                            let current = &children[index];
                            let mut expected = original.bounds;
                            if shared && index == 0 { expected.right = stock[4].bounds.right; }
                            assert_eq!((current.bounds, current.background), (expected, original.background));
                            match (&current.content, &original.content) {
                                (Content::Frame { children: a }, Content::Frame { children: b }) => assert!(std::ptr::eq(*a, *b)),
                                (Content::Text { text: a }, Content::Text { text: b }) => assert_eq!(a, b),
                                (Content::Button { label_layout: la, label: a, action: aa, enabled: ea },
                                 Content::Button { label_layout: lb, label: b, action: ab, enabled: eb }) =>
                                    assert_eq!((la, a, aa, ea), (lb, b, ab, eb)),
                                _ => panic!("stock content kind changed"),
                            }
                        }
                        let slot = &children[1];
                        let Content::PassThroughFrame { children: child } = &slot.content else { panic!("same slot kind"); };
                        assert_eq!(child.len(), 1);
                        if shared {
                            assert_eq!((slot.bounds.left, slot.bounds.right), (stock[5].bounds.left, stock[5].bounds.right));
                            assert!(children[0].bounds.right < slot.bounds.left);
                        }
                        let expected = offer.map(|(entry, _)| entry.slot).unwrap_or(IRect::new(0, 0, 0, 0));
                        assert_eq!(slot.bounds, expected);
                        assert_eq!(child[0].bounds,
                            IRect::new(0, 0, expected.right - expected.left, expected.bottom - expected.top));
                        let id = if offered { ActionId(55) } else { ActionId(0) };
                        assert!(matches!(child[0].content,
                            Content::Button { label: "Zoom in", action, enabled, .. } if action == id && enabled == offered));
                    });
                });
        }
    }

    fn stock_root<R>(w: i32, h: i32, status: &str, inspect: impl FnOnce(&Node<'_>) -> R) -> R {
        let reader = ReaderLayout::new(w, h, 1.0);
        let (bw, bh) = reader.body_size();
        let fitted_w = (600 * bh / 800).min(bw);
        let left = (bw - fitted_w) / 2;
        let body = [ui!(frame(IRect::new(left, 0, left + fitted_w, bh), None) {})];
        reader.with_body_node(ReaderText { scope: "PDF · Page 5 of 12", status, body: "" },
            ReaderActions {
                back: ReaderAction { label: "Back", action: 9, enabled: true },
                paging: Some(ReaderPaging {
                    previous: ReaderAction { label: "Previous", action: 10, enabled: true },
                    next: ReaderAction { label: "Next", action: 11, enabled: true },
                }),
            }, ReaderPalette::Inherit, |bounds, _| ui!(frame(bounds, None, &body)), inspect)
    }

    #[test]
    fn stale_split_header_offer_cannot_displace_the_pager_or_arm_zoom() {
        let zoom = ZoomLayout::new(IRect::new(0, 0, 256, 502), 1.0, 1.0).unwrap();
        stock_root(256, 502, "", |root| {
            let entry = fit_entry(root, zoom).unwrap();
            let stock = stock_fit_children(root).unwrap();
            for i in [0, 1] {
                let mut nodes = stock.each_ref().map(borrow_stock_fit);
                if i == 0 { nodes[5].bounds.left = nodes[4].bounds.right; } // no gap
                else { nodes[5].bounds.left = nodes[5].bounds.right - 103; } // too narrow
                let changed = ui!(frame(root.bounds, root.background, &nodes));
                assert!(fit_entry(&changed, zoom).is_none());
                with_stable_fit_zoom_node(&changed, Some((entry, ActionId(71))), |current| {
                    let Content::Frame { children } = current.content else { panic!() };
                    assert_eq!(children[0].bounds, stock[0].bounds); // full Back restored
                    assert_eq!(children[1].bounds, IRect::new(0, 0, 0, 0));
                    assert_eq!(children[6].bounds, nodes[5].bounds);
                });
            }
        });
    }

    #[test]
    fn font_two_fit_borrows_only_empty_status_without_changing_the_fitted_body() {
        let layout = ZoomLayout::new(IRect::new(0, 0, 800, 1000), 1.0, 2.0).unwrap();
        stock_root(800, 1000, "", |root| {
            let stock = stock_fit_children(root).unwrap();
            let entry = fit_entry(root, layout).unwrap();
            assert_eq!((entry.slot, entry.extra), (IRect::new(544, 12, 720, 76), 8));
            assert_eq!(stock[0].bounds, IRect::new(80, 12, 256, 68));
            assert_eq!(stock[1].bounds, IRect::new(80, 68, 720, 122));
            assert_eq!(stock[2].bounds, IRect::new(80, 122, 720, 162));
            with_stable_fit_zoom_node(root, Some((entry, ActionId(55))), |node| {
                let Content::Frame { children } = &node.content else { panic!("Fit frame"); };
                assert_eq!((node.bounds, node.background, children.len()), (root.bounds, root.background, 7));
                assert_eq!(children[0].bounds, IRect::new(80, 12, 256, 76));
                assert!(matches!(children[0].content,
                    Content::Button { label: "Back", action: ActionId(9), enabled: true, .. }));
                assert_eq!(children[1].bounds, entry.slot);
                let Content::PassThroughFrame { children: zoom } = &children[1].content else { panic!("Zoom slot"); };
                assert_eq!(zoom[0].bounds, IRect::new(0, 0, 176, 64));
                assert!(matches!(zoom[0].content, Content::Button { label: "Zoom in", action: ActionId(55), enabled: true, .. }));
                assert_eq!(children[2].bounds, IRect::new(80, 76, 720, 130));
                assert!(matches!(children[2].content, Content::Text { text: "PDF · Page 5 of 12" }));
                assert_eq!(children[3].bounds, IRect::new(80, 130, 720, 162));
                assert!(matches!(children[3].content, Content::Text { text: "" }));
                let Content::Frame { children: old_body } = stock[3].content else { panic!("old body"); };
                let Content::Frame { children: same_body } = children[4].content else { panic!("same body"); };
                assert!(std::ptr::eq(old_body, same_body));
                assert_eq!(same_body[0].bounds, IRect::new(37, 0, 602, 754));
                for i in 3..6 {
                    assert_eq!(children[i + 1].bounds, stock[i].bounds);
                    assert_eq!(children[i + 1].background, stock[i].background);
                }
                assert!(matches!(children[5].content,
                    Content::Button { label: "Previous", action: ActionId(10), enabled: true, .. }));
                assert!(matches!(children[6].content,
                    Content::Button { label: "Next", action: ActionId(11), enabled: true, .. }));
            });
        });
    }

    #[test]
    fn borrowed_header_offer_is_rechecked_and_never_arms_on_an_unproven_root() {
        fn dormant(root: &Node<'_>, entry: FitEntry, action: ActionId) {
            let stock = stock_fit_children(root).unwrap();
            with_stable_fit_zoom_node(root, Some((entry, action)), |node| {
                let Content::Frame { children } = &node.content else { panic!("Fit frame"); };
                assert_eq!(children.len(), 7);
                assert_eq!(children[0].bounds, stock[0].bounds);
                assert_eq!(children[2].bounds, stock[1].bounds);
                assert_eq!(children[3].bounds, stock[2].bounds);
                let Content::PassThroughFrame { children: zoom } = &children[1].content else { panic!("dormant slot"); };
                assert_eq!(children[1].bounds, IRect::new(0, 0, 0, 0));
                assert_eq!(zoom[0].bounds, IRect::new(0, 0, 0, 0));
                assert!(matches!(zoom[0].content, Content::Button { action: ActionId(0), enabled: false, .. }));
            });
        }

        let layout = ZoomLayout::new(IRect::new(0, 0, 800, 1000), 1.0, 2.0).unwrap();
        let old = stock_root(800, 1000, "", |root| {
            let entry = fit_entry(root, layout).unwrap();
            dormant(root, entry, ActionId(0));
            // Same outer bounds, but the current scope/status adjacency is no longer stock.
            let mut children = stock_fit_children(root).unwrap().each_ref().map(borrow_stock_fit);
            children[1].bounds.bottom -= 1;
            let mismatch = ui!(frame(root.bounds, None, &children));
            assert!(fit_entry(&mismatch, layout).is_none());
            dormant(&mismatch, entry, ActionId(55));
            entry
        });
        for status in ["Loading page 5…", "Could not load page 5.", " "] {
            stock_root(800, 1000, status, |root| {
                assert!(fit_entry(root, layout).is_none()); // Exactly empty, not trimmed.
                dormant(root, old, ActionId(55));
            });
        }
        stock_root(802, 1000, "", |root| {
            let other = ZoomLayout::new(root.bounds, 1.0, 2.0).unwrap();
            assert!(fit_entry(root, other).is_some());
            dormant(root, old, ActionId(55)); // A real new grant does not revive this old one.
        });
        stock_root(1600, 1400, "", |root| {
            let large = ZoomLayout::new(root.bounds, 1.0, 4.0).unwrap();
            let stock = stock_fit_children(root).unwrap();
            assert_eq!(large.min_button.1, 112);
            assert_eq!(stock[0].bounds.bottom - stock[0].bounds.top, 56);
            assert_eq!(stock[2].bounds.bottom - stock[2].bounds.top, 40);
            assert!(fit_entry(root, large).is_none()); // Need 56px, but only 40px is empty.
        });
    }

    #[test]
    fn retry_keeps_distinct_mounted_controls_and_names_the_failed_page() {
        let layout = ZoomLayout::new(IRect::new(0, 0, 1144, 1092), 2.0, 1.0).unwrap();
        let source = source((450, 600), 450);
        let plan = layout.measure(source, ZoomPose::CENTER).unwrap();
        let actions = ZoomActions { fit: ActionId(1), pan: [None; 4] };
        let stale = ZoomLayout::new(IRect::new(0, 0, 1180, 1092), 2.0, 1.0).unwrap();
        for (layout, stage, offered, expected) in [
            (layout, ZoomStage::Loading, false, "Rendering detail…"),
            (layout, ZoomStage::Retry { page: u32::MAX, plan, action: ActionId(7), scales: (2.0, 1.0) }, true, "Detail unavailable"),
            (stale, ZoomStage::Retry { page: 2, plan, action: ActionId(7), scales: (2.0, 1.0) }, false, "Detail unavailable"),
            (layout, ZoomStage::Failed, false, "Detail unavailable"),
        ] {
            layout.with_node(ActionId(9), actions, stage, |_, _: &u8| panic!("no detail pixels"), |root| {
                let Content::Frame { children } = &root.content else { panic!("zoom root") };
                let [back, fit, _, clip, slot, bank, ..] = *children else { panic!("changed window shape") };
                assert!(matches!(back.content, Content::Button { label: "Back", enabled: true, .. }));
                assert!(matches!(fit.content, Content::Button { label: "Fit page", enabled: true, .. }));
                assert!(matches!(clip.content, Content::Frame { children: [] }));
                #[cfg(feature = "managed-document-editor")]
                assert_zoom_status(children, layout.status, expected);
                #[cfg(not(feature = "managed-document-editor"))]
                assert!(matches!(children[2].content, Content::Text { text } if text == expected));
                let Content::PassThroughFrame { children: [retry] } = slot.content else { panic!("retry slot") };
                let Content::PassThroughFrame { children: pans } = bank.content else { panic!("pan bank") };
                assert_eq!(pans.len(), 4);
                assert!(pans.iter().all(|p| matches!(p.content, Content::Button { enabled: false, .. })));
                assert_eq!(inside(root.bounds, bank.bounds), !offered);
                if offered {
                    assert!(inside(clip.bounds, slot.bounds));
                    let tile = plan.destination;
                    assert_eq!(slot.bounds.right, clip.bounds.left + tile.right - 16);
                    assert_eq!(slot.bounds.top, clip.bounds.top + tile.top + 16);
                    assert!(matches!(retry.content, Content::Button {
                        label: "Retry page 4294967296", action: ActionId(7), enabled: true, .. }));
                } else {
                    assert_eq!(slot.bounds, IRect::new(0, 0, 0, 0));
                    assert!(matches!(retry.content, Content::Button { action: ActionId(0), enabled: false, .. }));
                }
            });
        }
    }

    #[test]
    fn a_thin_page_keeps_a_full_retry_target_outside_the_unusable_tile() {
        let layout = ZoomLayout::new(IRect::new(0, 0, 720, 990), 2.0, 1.25).unwrap();
        let plan = layout.measure(source((62, 600), 62), ZoomPose::CENTER).unwrap();
        let retry = layout.retry_bounds(plan, ErrorSizing::new(2.0, 1.25, 1));
        assert!(inside(layout.root, retry) && !overlap(layout.clip(), retry));
        assert!(retry.right - retry.left >= layout.min_button.0 && retry.bottom - retry.top >= layout.min_button.1);
    }

    #[cfg(feature = "managed-document-editor")]
    fn assert_zoom_status(nodes: &[Node<'_>], bounds: IRect, status: &str) {
        const EMPTY: IRect = IRect::new(0, 0, 0, 0);
        let failed = status == "Detail unavailable";
        let [_, _, ordinary, _, _, _, live] = nodes else { panic!("missing zoom live region") };
        assert_eq!(ordinary.bounds, if failed { EMPTY } else { bounds });
        assert!(matches!(ordinary.content, Content::Text { text } if text == if failed { "" } else { status }));
        assert_eq!(live.bounds, if failed { bounds } else { EMPTY });
        let Content::PassThroughFrame { children: [label] } = live.content else { panic!("live slot") };
        assert_eq!(label.bounds, IRect::new(0, 0, bounds.right - bounds.left, bounds.bottom - bounds.top));
        assert!(matches!(label.content, Content::AndroidPoliteStatus { text } if text == if failed { status } else { "" }));
    }

    #[test]
    fn stock_zoom_actions_remain_outside_clip_and_only_exact_idle_detail_mounts() {
        let layout = ZoomLayout::new(IRect::new(0, 0, 1144, 1092), 2.0, 1.0).unwrap();
        let source = source((450, 600), 450);
        let plan = layout.measure(source, ZoomPose::CENTER).unwrap();
        let stale_layout = ZoomLayout::new(IRect::new(0, 0, 1150, 1092), 2.0, 1.0).unwrap();
        let actions = ZoomActions { fit: ActionId(1), pan: [None, None, Some(ActionId(2)), Some(ActionId(3))] };
        let image = 7u8;
        for (layout, stage, ready, status) in [
            (layout, ZoomStage::Loading, false, "Rendering detail…"),
            (layout, ZoomStage::Failed, false, "Detail unavailable"),
            (layout, ZoomStage::Displayed { page: 4, plan, image: &image, update: ZoomUpdate::Loading }, false, "Rendering detail…"),
            (layout, ZoomStage::Displayed { page: 4, plan, image: &image, update: ZoomUpdate::Failed }, false, "Detail unavailable"),
            (stale_layout, ZoomStage::Displayed { page: 4, plan, image: &image, update: ZoomUpdate::Idle }, false, "Detail unavailable"),
            (layout, ZoomStage::Displayed { page: 4, plan, image: &image, update: ZoomUpdate::Idle }, true, "Page 5 · 2×"),
        ] {
            let mut called = false;
            layout.with_node(ActionId(9), actions, stage, |dest, held| {
                assert_eq!((dest, *held), (plan.destination, 7));
                called = true;
                ui!(frame(dest, None) {}) // opaque fixture only, not an Android render
            }, |root| {
                let Content::Frame { children } = &root.content else { panic!("zoom root"); };
                assert_eq!(children[3].bounds, layout.clip());
                let Content::Frame { children: pixels } = &children[3].content else { panic!("clip"); };
                assert_eq!(pixels.len(), usize::from(ready));
                assert!(matches!(children[1].content, Content::Button { label: "Fit page", action: ActionId(1), enabled: true, .. }));
                #[cfg(feature = "managed-document-editor")]
                assert_zoom_status(children, layout.status, status);
                #[cfg(not(feature = "managed-document-editor"))]
                assert!(matches!(children[2].content, Content::Text { text } if text == status));
                let Content::PassThroughFrame { children: pans } = children[5].content else { panic!("pan bank") };
                for (node, name, id) in [(0, "Pan left", None), (1, "Pan right", None),
                    (2, "Pan up", Some(ActionId(2))), (3, "Pan down", Some(ActionId(3)))] {
                    let want = id.filter(|_| ready);
                    assert!(!overlap(layout.clip(), pans[node].bounds));
                    assert!(matches!(pans[node].content, Content::Button { label, action, enabled, .. }
                        if label == name && enabled == want.is_some() && action == want.unwrap_or(ActionId(0))));
                }
            });
            assert_eq!(called, ready);
        }
    }
}
