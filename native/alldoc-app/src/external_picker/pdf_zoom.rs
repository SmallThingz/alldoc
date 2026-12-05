//! Discrete original-page detail. Coordinates stay in app content; no edge-to-edge,
//! gesture, viewer rotation, or bitmap-upscaling policy is declared here.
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
        if clip_bottom - clip_top < min_clip || inner < min_clip { return None; }
        let rect = |l, t, r, b| IRect::new(l as i32, t as i32, r as i32, b as i32);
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

    pub(super) fn with_node<'a, I: 'a, R>(
        self, back: ActionId, actions: ZoomActions, stage: ZoomStage<'a, I>,
        image_node: impl FnOnce(IRect, &'a I) -> Node<'a>, submit: impl FnOnce(&Node<'_>) -> R,
    ) -> R {
        let (detail, status, can_pan) = match stage {
            ZoomStage::Loading => (None, "Rendering detail…", false),
            ZoomStage::Failed => (None, "Detail unavailable", false),
            ZoomStage::Displayed { plan, image, update: ZoomUpdate::Idle } if plan.fits(self) => {
                (Some(image_node(plan.destination, image)), "Zoomed detail", true)
            }
            // The sole worker may hold a new candidate only after the old crop
            // was withdrawn. Even a supplied old crop is not mounted here.
            ZoomStage::Displayed { update: ZoomUpdate::Loading, .. } => (None, "Rendering detail…", false),
            ZoomStage::Displayed { .. } => (None, "Detail unavailable", false),
        };
        let pan = |i: usize, label| {
            let id = actions.pan[i].filter(|_| can_pan);
            ui!(button(self.pan[i], None, label, id.unwrap_or(ActionId(0)), id.is_some()))
        };
        let children = [
            ui!(button(self.back, None, "Back", back, true)),
            ui!(button(self.fit, None, "Fit page", actions.fit, true)),
            ui!(text(self.status, None, status)),
            ui!(frame(self.clip, None, detail.as_slice())),
            pan(0, "Pan left"), pan(1, "Pan right"), pan(2, "Pan up"), pan(3, "Pan down"),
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
    Failed,
    Displayed { plan: ZoomPlan, image: &'a I, update: ZoomUpdate },
}

fn inside(outer: IRect, inner: IRect) -> bool {
    outer.left <= inner.left && inner.left < inner.right && inner.right <= outer.right
        && outer.top <= inner.top && inner.top < inner.bottom && inner.bottom <= outer.bottom
}

fn overlap(a: IRect, b: IRect) -> bool {
    a.left.max(b.left) < a.right.min(b.right) && a.top.max(b.top) < a.bottom.min(b.bottom)
}

/// Admit a real spare area beside Back, without moving the shared stock tree.
pub(super) fn fit_entry(root: &Node<'_>, layout: ZoomLayout) -> Option<IRect> {
    if root.bounds != layout.root { return None; }
    let [back, _, _, _, _, _] = stock_fit_children(root)?;
    if !inside(root.bounds, back.bounds)
        || !matches!(back.content, Content::Button { label: "Back", enabled: true, .. }) { return None; }
    let (w, h) = layout.min_button;
    let right = root.bounds.right - back.bounds.left;
    let slot = IRect::new(right.saturating_sub(w), back.bounds.top, right, back.bounds.top.saturating_add(h));
    (slot.left >= back.bounds.right && slot.bottom <= back.bounds.bottom && entry_free(root, slot)).then_some(slot)
}

fn entry_free(root: &Node<'_>, slot: IRect) -> bool {
    inside(root.bounds, slot)
        && matches!(&root.content, Content::Frame { children } if children.iter().all(|n| !overlap(n.bounds, slot)))
}

fn stock_fit_children<'a>(root: &Node<'a>) -> Option<&'a [Node<'a>; 6]> {
    let Content::Frame { children } = &root.content else { return None; };
    let stock: &[Node<'a>; 6] = (*children).try_into().ok()?;
    let [back, scope, status, body, previous, next] = stock;
    (matches!(back.content, Content::Button { label: "Back", .. })
        && matches!(scope.content, Content::Text { .. })
        && matches!(status.content, Content::Text { .. })
        && matches!(body.content, Content::Frame { .. })
        && matches!(previous.content, Content::Button { .. })
        && matches!(next.content, Content::Button { .. })).then_some(stock)
}

fn borrow_stock_fit<'a>(node: &Node<'a>) -> Node<'a> {
    let content = match node.content {
        Content::Frame { children } => Content::Frame { children },
        Content::Text { text } => Content::Text { text },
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
    root: &Node<'_>, offer: Option<(IRect, ActionId)>, submit: impl FnOnce(&Node<'_>) -> R,
) -> R {
    let Some([back, scope, status, body, previous, next]) = stock_fit_children(root) else { return submit(root); };
    let offer = offer.filter(|&(slot, action)| action != ActionId(0) && slot.left >= back.bounds.right
        && slot.top >= back.bounds.top && slot.bottom <= back.bounds.bottom && entry_free(root, slot));
    const EMPTY: IRect = IRect::new(0, 0, 0, 0);
    let (slot, id) = offer.unwrap_or((EMPTY, ActionId(0)));
    let button = ui!(button(IRect::new(0, 0, slot.right - slot.left, slot.bottom - slot.top), None,
        "Zoom in", id, offer.is_some()));
    // A zero-sized PassThroughFrame mounts and rebinds INVISIBLE on Core
    // 54ec6a66, excludes descendants from focus, and cancels pending subtree
    // input. The dormant stock child is also disabled with no owner action.
    let entry = Node {
        bounds: slot, background: None,
        content: Content::PassThroughFrame { children: std::slice::from_ref(&button) },
    };
    let children = [borrow_stock_fit(back), entry, borrow_stock_fit(scope), borrow_stock_fit(status),
        borrow_stock_fit(body), borrow_stock_fit(previous), borrow_stock_fit(next)];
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
                    with_fit_zoom_node(root, slot, ActionId(55), |node| {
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
        // Actual PDF stock body slots have 279/280px widths and 354px height;
        // the 600x800pt physical fit is unchanged at 265x354 on this edge.
        let metrics = PageMetrics::new(600, 800).unwrap();
        let painted_fit = [ui!(frame(IRect::new(7, 0, 272, 354), None) {})];
        for (w, offered) in [(311, false), (312, true), (311, false)] {
            let fit = ReaderLayout::new(w, 600, 1.0);
            let body = fit.body_size();
            assert_eq!(body, (w - 32, 354));
            assert_eq!(i64::from(body.1) * i64::from(metrics.width_points()) / i64::from(metrics.height_points()), 265);
            let zoom = ZoomLayout::new(IRect::new(0, 0, w, 600), 1.0, 1.0).unwrap();
            fit.with_body_node(ReaderText { scope: "PDF", status: "", body: "" }, actions,
                ReaderPalette::Inherit, |bounds, _| ui!(frame(bounds, None, &painted_fit)), |root| {
                    let stock = stock_fit_children(root).unwrap();
                    let offer = fit_entry(root, zoom).map(|slot| (slot, ActionId(55)));
                    assert_eq!(offer.is_some(), offered);
                    with_stable_fit_zoom_node(root, offer, |node| {
                        let Content::Frame { children } = &node.content else { panic!("canonical root"); };
                        assert_eq!(children.len(), 7);
                        assert_eq!((node.bounds, node.background), (root.bounds, root.background));
                        for (current, original) in [0, 2, 3, 4, 5, 6].into_iter().map(|i| &children[i]).zip(stock) {
                            assert_eq!((current.bounds, current.background), (original.bounds, original.background));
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
                        let expected = offer.map(|(r, _)| r).unwrap_or(IRect::new(0, 0, 0, 0));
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
            (layout, ZoomStage::Displayed { plan, image: &image, update: ZoomUpdate::Loading }, false, "Rendering detail…"),
            (layout, ZoomStage::Displayed { plan, image: &image, update: ZoomUpdate::Failed }, false, "Detail unavailable"),
            (stale_layout, ZoomStage::Displayed { plan, image: &image, update: ZoomUpdate::Idle }, false, "Detail unavailable"),
            (layout, ZoomStage::Displayed { plan, image: &image, update: ZoomUpdate::Idle }, true, "Zoomed detail"),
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
                assert!(matches!(children[2].content, Content::Text { text } if text == status));
                for (node, name, id) in [(4, "Pan left", None), (5, "Pan right", None),
                    (6, "Pan up", Some(ActionId(2))), (7, "Pan down", Some(ActionId(3)))] {
                    let want = id.filter(|_| ready);
                    assert!(!overlap(layout.clip(), children[node].bounds));
                    assert!(matches!(children[node].content, Content::Button { label, action, enabled, .. }
                        if label == name && enabled == want.is_some() && action == want.unwrap_or(ActionId(0))));
                }
            });
            assert_eq!(called, ready);
        }
    }
}
