//! One worker owns the bitmap until promotion. Resizing changes demand immediately,
//! but only the worker's terminal reply releases its outstanding request.
use crate::{
    platform_contract::Ticket,
    reader::{BaseTicket, ReaderRasters, RenderScope},
};
use native_ui::{IRect, android::AndroidBitmap, dsl::{ActionId, Node}, ui};
use smallthingz_native_ui::alldoc::{
    ReaderAction, ReaderActions, ReaderLayout, ReaderPaging, ReaderPalette, ReaderText,
    pdf::{Error, PageMetrics, PdfBitmap, RasterPlan, RasterSize},
};

const PREVIOUS: ActionId = ActionId(0x2502);
const NEXT: ActionId = ActionId(0x2503);
const RETRY: ActionId = ActionId(0x2506);

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(super) struct BaseRequest {
    pub(super) document: Ticket,
    pub(super) ticket: BaseTicket,
    pub(super) page: u32,
    body: (i32, i32),
    generation: u64,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(super) struct BasePlan {
    request: BaseRequest,
    metrics: PageMetrics,
    size: RasterSize,
    /// Nominal argument to retain_first. The component may further cap its output.
    pub(super) width: u32,
}

impl BaseRequest {
    pub(super) fn plan(self, metrics: PageMetrics) -> Result<BasePlan, Error> {
        let fit = aspect_fit(metrics, self.body).ok_or(Error::InvalidRaster)?;
        let width = ((fit.right - fit.left) as u32).min(RasterSize::WHOLE_MAX_WIDTH);
        let size = RasterPlan::whole(metrics, width)?.size();
        // A width rounded up to one pixel can still request a very tall whole page.
        if size.height() > (fit.bottom - fit.top) as u32 { return Err(Error::InvalidRaster); }
        Ok(BasePlan { request: self, metrics, size, width })
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(super) struct Candidate {
    plan: BasePlan,
    bytes: u32,
}

impl BasePlan {
    pub(super) fn candidate(self, bitmap: &PdfBitmap) -> Option<Candidate> {
        let bytes = bitmap.allocation_bytes();
        let min_bytes = u64::from(self.size.width()) * u64::from(self.size.height()) * 4;
        (bitmap.page_index() == self.request.page && bitmap.region().is_none()
            && bitmap.page_metrics() == self.metrics && bitmap.size() == self.size
            && (min_bytes..=RasterSize::MAX_RETAINED_ARGB_BYTES).contains(&u64::from(bytes)))
            .then_some(Candidate { plan: self, bytes })
    }
}

impl Candidate {
    pub(super) fn request(self) -> BaseRequest { self.plan.request }
}

pub(super) struct Promotion(Candidate);

pub(super) struct PreparedBase<I = AndroidBitmap> {
    candidate: Candidate,
    image: I,
}

impl Promotion {
    pub(super) fn request(&self) -> BaseRequest { self.0.request() }

    /// The worker matches its held request before consuming the bitmap.
    pub(super) fn prepare(self, held: BaseRequest, bitmap: PdfBitmap) -> Result<PreparedBase, Error> {
        if held != self.request() || self.0.plan.candidate(&bitmap) != Some(self.0) {
            return Err(Error::InvalidRaster);
        }
        Ok(PreparedBase { candidate: self.0, image: bitmap.into_image()? })
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(super) enum Completion { Installed, Failed, Stale }

#[derive(Clone, Copy)]
enum Load { Needed, Pending(BaseRequest), Ready, Failed(&'static str) }

pub(super) struct PdfPage<I = AndroidBitmap> {
    document: Ticket,
    count: u32,
    target: u32,
    generation: u64,
    layout: ReaderLayout,
    retry_height: i32,
    rasters: ReaderRasters,
    load: Load,
    shown: Option<PreparedBase<I>>,
}

impl<I> PdfPage<I> {
    pub(super) fn new(document: Ticket, scope: RenderScope, page_count: u32) -> Option<Self> {
        (1..=i32::MAX as u32).contains(&page_count).then(|| Self {
            document, count: page_count, target: 0, generation: 0,
            layout: ReaderLayout::new(0, 0, 1.0), retry_height: 0,
            rasters: ReaderRasters::open(scope, 0), load: Load::Needed, shown: None,
        })
    }

    pub(super) fn set_viewport(&mut self, width: i32, height: i32, density: f32) {
        let layout = ReaderLayout::new(width, height, density);
        if layout.body_size() != self.layout.body_size() {
            self.generation = self.generation.checked_add(1).expect("PDF viewport generation exhausted");
            if matches!(self.load, Load::Ready) { self.load = Load::Needed; }
        }
        let density = if density.is_finite() && density > 0.0 { density } else { 1.0 };
        self.retry_height = ((48.0 * density).round() as i32).max(1);
        self.layout = layout;
    }

    fn destination(&self, action: ActionId) -> Option<u32> {
        match action {
            PREVIOUS => self.target.checked_sub(1),
            NEXT if self.target + 1 < self.count => Some(self.target + 1),
            _ => None,
        }
    }

    pub(super) fn navigate(&mut self, action: ActionId) -> bool {
        if action == RETRY {
            if !matches!(self.load, Load::Failed(_)) { return false; }
            self.load = Load::Needed;
            return true;
        }
        let Some(page) = self.destination(action) else { return false };
        match self.load {
            // A -> B -> A must not revive a cancelled page ticket.
            Load::Pending(r) => self.rasters.cancel_base(r.ticket),
            Load::Failed(_) | Load::Needed if self.rasters.base(self.target).is_none() => self.rasters.evict(self.target),
            _ => {}
        }
        self.target = page;
        if !matches!(self.load, Load::Pending(_)) { self.load = Load::Needed; }
        true
    }

    fn wanted(&self, r: BaseRequest) -> bool {
        r.page == self.target && r.generation == self.generation && r.body == self.layout.body_size()
    }

    pub(super) fn take_request(&mut self) -> Option<BaseRequest> {
        let body = self.layout.body_size();
        if !matches!(self.load, Load::Needed) || body.0 <= 0 || body.1 <= 0 { return None; }
        if self.shown.as_ref().is_some_and(|base| self.wanted(base.candidate.request())) {
            self.load = Load::Ready;
            return None;
        }
        let r = BaseRequest {
            document: self.document, ticket: self.rasters.begin_base(self.target)?,
            page: self.target, body, generation: self.generation,
        };
        self.load = Load::Pending(r);
        Some(r)
    }

    fn admissible(&self, r: BaseRequest) -> bool {
        self.wanted(r) && self.rasters.base_completion_current(r.ticket)
    }

    /// On rejection, discard on the originating worker and await its idle acknowledgment.
    pub(super) fn preflight(&self, candidate: Candidate) -> Option<Promotion> {
        let r = candidate.request();
        (matches!(self.load, Load::Pending(held) if held == r) && self.admissible(r))
            .then_some(Promotion(candidate))
    }

    /// Err carries the original request after failure or acknowledged disposal.
    /// A foreign or duplicate acknowledgment cannot release the current worker slot.
    pub(super) fn finish_idle(&mut self, result: Result<PreparedBase<I>, (BaseRequest, &'static str)>) -> Completion {
        let r = match &result { Ok(base) => base.candidate.request(), Err((r, _)) => *r };
        if !matches!(self.load, Load::Pending(held) if held == r) { return Completion::Stale; }
        if !self.admissible(r) || !self.rasters.finish_base(r.ticket, result.is_ok()) {
            self.rasters.cancel_base(r.ticket);
            if self.rasters.base(r.page).is_none() { self.rasters.evict(r.page); }
            self.load = Load::Needed;
            return Completion::Stale;
        }
        let prepared = match result {
            Ok(base) => base,
            Err((_, reason)) => {
                self.load = Load::Failed(reason);
                return Completion::Failed;
            }
        };
        if let Some(old) = self.shown.replace(prepared) {
            let old_page = old.candidate.request().page;
            if old_page != r.page { self.rasters.evict(old_page); }
        }
        self.load = Load::Ready;
        Completion::Installed
    }
}

impl PdfPage {
    pub(super) fn with_node<R>(&self, back: ActionId, submit: impl FnOnce(&Node<'_>) -> R) -> R {
        let (width, height) = self.layout.body_size();
        // Keep Back and both paging buttons in their usual slots. On failure,
        // fit the retained image above Retry rather than obscuring its pixels.
        let failed = matches!(self.load, Load::Failed(_));
        let row = if failed {
            self.retry_height.min(if self.shown.is_some() { height / 2 + height % 2 } else { height })
        } else { 0 };
        let leaf = self.shown.as_ref().and_then(|base| {
            let bounds = aspect_fit(base.candidate.plan.metrics, (width, height - row))?;
            Some(Node::android_bitmap(bounds, &base.image))
        });
        let retry = failed.then(|| ui!(button(IRect::new(0, height - row, width, height), None,
            "Retry page", RETRY, true)));
        let (both, single);
        let children = match (leaf, retry) {
            (Some(image), Some(button)) => { both = [image, button]; &both[..] }
            (image, button) => { single = image.or(button); single.as_slice() }
        };
        let shown = self.shown.as_ref().map(|base| base.candidate.request().page);
        let scope = format!("PDF · Page {} of {}", shown.unwrap_or(self.target) + 1, self.count);
        let page = self.target + 1;
        let status = match self.load {
            Load::Ready => String::new(),
            Load::Failed(reason) => format!("Could not load page {page}: {reason}"),
            Load::Pending(r) if self.wanted(r) => format!("Loading page {page}…"),
            _ => format!("Waiting for page {page}."),
        };
        let pager = |label, action: ActionId| ReaderAction {
            label, action: action.0, enabled: self.destination(action).is_some(),
        };
        self.layout.with_body_node(
            ReaderText { scope: &scope, status: &status, body: "" },
            ReaderActions {
                back: ReaderAction { label: "Back", action: back.0, enabled: true },
                paging: Some(ReaderPaging { previous: pager("Previous", PREVIOUS), next: pager("Next", NEXT) }),
            },
            ReaderPalette::Inherit,
            |bounds, _| ui!(frame(bounds, None, children)),
            submit,
        )
    }
}

fn aspect_fit(page: PageMetrics, (width, height): (i32, i32)) -> Option<IRect> {
    if width <= 0 || height <= 0 { return None; }
    let (pw, ph) = (i64::from(page.width_points()), i64::from(page.height_points()));
    let (w, h) = (i64::from(width), i64::from(height));
    let (dw, dh) = if w * ph <= h * pw {
        (width, (w * ph / pw).max(1) as i32)
    } else {
        ((h * pw / ph).max(1) as i32, height)
    };
    let (x, y) = ((width - dw) / 2, (height - dh) / 2);
    Some(IRect::new(x, y, x + dw, y + dh))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::platform_contract::{Command, ContentUri, PlatformOwner};

    fn reader() -> PdfPage<u8> {
        reader_with_count(3)
    }

    fn reader_with_count<I>(count: u32) -> PdfPage<I> {
        let mut owner = PlatformOwner::new().unwrap();
        let uri = ContentUri::parse("content://test/document/id").unwrap();
        let effect = owner.request(Command::OpenRead(uri)).unwrap();
        let document = owner.dispatch(effect).unwrap().0;
        let mut page = PdfPage::new(document, RenderScope { document: 1, lease: 2, generation: 3 }, count).unwrap();
        page.set_viewport(1144, 1092, 2.0);
        page
    }

    fn portrait() -> PageMetrics { PageMetrics::new(600, 900).unwrap() }

    fn candidate(r: BaseRequest) -> Candidate {
        let plan = r.plan(portrait()).unwrap();
        Candidate { plan, bytes: (plan.size.pixel_count() * 4) as u32 }
    }

    // An identifiable payload exercises the same owner-side swap without an Android VM.
    fn prepared(r: BaseRequest, image: u8) -> PreparedBase<u8> {
        PreparedBase { candidate: candidate(r), image }
    }

    #[test]
    fn worker_width_fits_the_measured_body_and_preserves_the_component_plan() {
        let mut page = reader();
        let r = page.take_request().unwrap();
        assert_eq!(r.body, (1080, 600));
        assert_eq!(aspect_fit(portrait(), r.body), Some(IRect::new(340, 0, 740, 600)));
        let plan = r.plan(portrait()).unwrap();
        assert_eq!(plan.width, 400);
        assert_eq!(plan.size, RasterPlan::whole(portrait(), 400).unwrap().size());
        assert_eq!(aspect_fit(portrait(), (0, 1)), None);
        let strip = PageMetrics::new(1, i32::MAX as u32).unwrap();
        assert_eq!(aspect_fit(strip, (2, 1)), Some(IRect::new(0, 0, 1, 1)));
        let tiny = BaseRequest { body: (2, 1), ..r };
        assert!(RasterPlan::whole(strip, 1).unwrap().size().height() > 1);
        assert_eq!(tiny.plan(strip), Err(Error::InvalidRaster));
        assert_eq!(tiny.plan(PageMetrics::new(1, 1).unwrap()).unwrap().size.height(), 1);

        page.set_viewport(20_000, 30_000, 10.0);
        assert_eq!(page.finish_idle(Err((r, "obsolete"))), Completion::Stale);
        let square = PageMetrics::new(100, 100).unwrap();
        let plan = page.take_request().unwrap().plan(square).unwrap();
        assert_eq!(plan.width, RasterSize::WHOLE_MAX_WIDTH);
        assert_eq!(plan.size, RasterPlan::whole(square, plan.width).unwrap().size());
        assert!(plan.size.width() < plan.width);
    }

    #[test]
    fn same_width_height_change_then_return_rejects_the_original_even_after_preflight() {
        let mut page = reader();
        let a = page.take_request().unwrap();
        let permit = page.preflight(candidate(a)).unwrap();
        page.set_viewport(1144, 942, 2.0);
        assert_eq!(page.layout.body_size(), (1080, 450));
        assert!(page.preflight(candidate(a)).is_none());
        assert!(page.take_request().is_none());
        page.set_viewport(1144, 1092, 2.0);
        assert_eq!(page.layout.body_size(), a.body);
        assert!(page.preflight(candidate(a)).is_none());
        assert_eq!(page.finish_idle(Ok(prepared(permit.request(), 1))), Completion::Stale);
        assert!(page.shown.is_none());
        let latest = page.take_request().unwrap();
        assert!(latest.generation > a.generation);
        assert_ne!(latest.ticket, a.ticket);
        page.set_viewport(1144, 1092, 2.0);
        assert!(page.preflight(candidate(latest)).is_some());
    }

    #[test]
    fn resize_keeps_the_requested_page_and_pixels_until_matching_idle_and_install() {
        let mut page = reader();
        let first = page.take_request().unwrap();
        assert_eq!(page.finish_idle(Ok(prepared(first, 11))), Completion::Installed);
        assert!(page.navigate(NEXT));
        let next = page.take_request().unwrap();
        page.set_viewport(1144, 942, 2.0);
        assert!(page.preflight(candidate(next)).is_none());

        let foreign = reader().take_request().unwrap();
        assert!(page.preflight(candidate(foreign)).is_none());
        assert_eq!(page.finish_idle(Err((foreign, "obsolete"))), Completion::Stale);
        assert!(page.take_request().is_none());
        assert_eq!(page.finish_idle(Err((next, "obsolete"))), Completion::Stale);
        let retry = page.take_request().unwrap();
        assert_eq!(retry.page, 1);
        assert_eq!(retry.plan(portrait()).unwrap().width, 300);
        assert_eq!(page.finish_idle(Err((next, "obsolete"))), Completion::Stale);
        assert_eq!(page.shown.as_ref().unwrap().image, 11);
        assert_eq!(page.rasters.base(0), Some(first.ticket));
        assert!(page.preflight(candidate(retry)).is_some());
        assert_eq!(page.finish_idle(Ok(prepared(retry, 22))), Completion::Installed);
        assert_eq!(page.shown.as_ref().unwrap().image, 22);
        assert_eq!(page.rasters.base(0), None);
        assert!(page.take_request().is_none());
    }

    #[test]
    fn one_page_retries_only_on_explicit_action_with_a_fresh_ticket() {
        let mut page = reader_with_count::<u8>(1);
        let first = page.take_request().unwrap();
        assert!(!page.navigate(RETRY));
        assert_eq!(page.finish_idle(Err((first, "Allocation failed."))), Completion::Failed);
        assert!(!page.navigate(PREVIOUS) && !page.navigate(NEXT));
        assert!(page.take_request().is_none());
        page.set_viewport(1144, 1092, 2.0);
        assert!(page.take_request().is_none());
        page.set_viewport(0, 0, 1.0);
        assert!(page.take_request().is_none());
        page.set_viewport(480, 960, 1.0);
        assert!(page.take_request().is_none());
        assert!(matches!(page.load, Load::Failed("Allocation failed.")));

        assert!(page.navigate(RETRY));
        assert!(!page.navigate(RETRY)); // Already accepted, even before dispatch.
        let retry = page.take_request().unwrap();
        assert_eq!((retry.document, retry.page), (first.document, first.page));
        assert_ne!(retry.ticket, first.ticket);
        assert_eq!(retry.body, page.layout.body_size());
        assert!(!page.navigate(RETRY));
        assert!(page.take_request().is_none());
        assert_eq!(page.finish_idle(Err((first, "Old failure."))), Completion::Stale);
        assert_eq!(page.finish_idle(Ok(prepared(first, 1))), Completion::Stale);
        assert!(page.preflight(candidate(retry)).is_some());
        assert_eq!(page.finish_idle(Ok(prepared(retry, 2))), Completion::Installed);
        assert_eq!(page.rasters.base(0), Some(retry.ticket));
        assert_eq!(page.shown.as_ref().unwrap().image, 2);
        assert!(!page.navigate(RETRY));
        assert!(page.take_request().is_none());
    }

    #[test]
    fn failed_page_exposes_stock_retry_reason_and_both_navigation_actions() {
        use native_ui::dsl::Content;
        fn visible(node: &Node<'_>, label: &str, action: Option<ActionId>) -> bool {
            match node.content {
                Content::Button { label: name, action: id, enabled: true, .. } =>
                    action == Some(id) && name == label && node.bounds.right > node.bounds.left
                        && node.bounds.bottom > node.bounds.top,
                Content::Text { text } => action.is_none() && text == label,
                Content::Frame { children } => children.iter().any(|child| visible(child, label, action)),
                _ => false,
            }
        }
        let mut page = reader_with_count::<AndroidBitmap>(3);
        let back = ActionId(9);
        assert!(page.navigate(NEXT));
        let r = page.take_request().unwrap();
        let has_retry = |node: &Node<'_>| visible(node, "Retry page", Some(RETRY));
        assert!(!page.with_node(back, has_retry));
        assert_eq!(page.finish_idle(Err((r, "Render failed."))), Completion::Failed);
        page.with_node(back, |node| {
            assert!(has_retry(node));
            assert!(visible(node, "Could not load page 2: Render failed.", None));
            for (label, id) in [("Back", back), ("Previous", PREVIOUS), ("Next", NEXT)] {
                assert!(visible(node, label, Some(id)));
            }
        });
        assert!(page.navigate(RETRY));
        assert!(!page.with_node(back, has_retry));
    }

    #[test]
    fn hidden_body_waits_for_idle_and_failed_navigation_keeps_the_last_shown_page() {
        let mut page = reader();
        let first = page.take_request().unwrap();
        assert_eq!(page.finish_idle(Ok(prepared(first, 1))), Completion::Installed);
        assert!(page.navigate(NEXT));
        let obsolete = page.take_request().unwrap();
        assert!(page.navigate(NEXT)); // The newest target survives the outstanding call.
        page.set_viewport(0, 0, 1.0);
        assert_eq!(page.finish_idle(Err((obsolete, "obsolete"))), Completion::Stale);
        assert!(page.take_request().is_none());
        page.set_viewport(1144, 942, 2.0);
        let current = page.take_request().unwrap();
        assert_eq!(current.page, 2);
        assert_eq!(page.finish_idle(Err((current, "Render failed."))), Completion::Failed);
        assert!(page.take_request().is_none());
        page.set_viewport(0, 0, 1.0);
        page.set_viewport(1144, 1092, 2.0);
        assert!(page.take_request().is_none());
        assert_eq!(page.shown.as_ref().unwrap().image, 1);
        assert_eq!(page.rasters.base(0), Some(first.ticket));
        assert!(page.navigate(RETRY));
        let retry = page.take_request().unwrap();
        assert_eq!(retry.page, current.page);
        assert_ne!(retry.ticket, current.ticket);
        assert_eq!(page.finish_idle(Ok(prepared(current, 9))), Completion::Stale);
        assert_eq!(page.shown.as_ref().unwrap().image, 1);
        assert_eq!(page.finish_idle(Err((retry, "Still unavailable."))), Completion::Failed);
        assert!(page.navigate(PREVIOUS));
        assert_eq!(page.take_request().unwrap().page, 1);
    }
}
