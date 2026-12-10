//! One worker owns the bitmap until promotion. Resizing changes demand immediately,
//! but only the worker's terminal reply releases its outstanding request.
use super::pdf_error::{ErrorLayout, ErrorSizing};
use crate::{
    platform_contract::Ticket,
    reader::{BaseTicket, ReaderRasters, RenderScope},
};
use native_ui::{IRect, android::AndroidBitmap, dsl::{ActionId, Content, Node}, ui};
use smallthingz_native_ui::alldoc::{
    ReaderAction, ReaderActions, ReaderLayout, ReaderPaging, ReaderPalette, ReaderText,
    pdf::{Error, PageMetrics, PdfBitmap, PdfPaperInk, RasterPlan, RasterSize},
};

// Preserve the pre-cache replacement envelope: one shown lease and one worker
// lease, each validated by Components. Android/GPU lifetimes are not an RSS cap.
const LIVE_BITMAP_BYTES: u64 = 2 * RasterSize::MAX_RETAINED_ARGB_BYTES;

// A pager belongs to the admitted document, not just to the current button label.
// Retries and pager pairs share one non-recycling range, distinct from Home and zoom.
use std::sync::atomic::{AtomicU32, Ordering};
const PDF_ACTIONS: std::ops::Range<u32> = 0x0300_0000..0x0400_0000;
static NEXT_ACTION: AtomicU32 = AtomicU32::new(PDF_ACTIONS.start);
const DISABLED_PAGER: u32 = 0x2502;

fn reserve_actions(next: &AtomicU32, count: u32) -> Option<ActionId> {
    next.fetch_update(Ordering::Relaxed, Ordering::Relaxed, |id|
        id.checked_add(count).filter(|end| *end <= PDF_ACTIONS.end)).ok().map(ActionId)
}

/// Same-page resizes may improve resolution, but must not silently recolor the page.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum Replacement { Independent, Preserve, Refit, Retry }

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(super) struct BaseRequest {
    pub(super) document: Ticket,
    pub(super) ticket: BaseTicket,
    pub(super) page: u32,
    pub(super) appearance: Option<PdfPaperInk>,
    replacement: Replacement,
    shown_bytes: u32,
    /// Exact displayed source to retain while the worker stages this candidate.
    pub(super) shown_ticket: Option<BaseTicket>,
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
    pub(super) fn allows_appearance(self, shown: Option<PdfPaperInk>, incoming: Option<PdfPaperInk>) -> bool {
        self.replacement == Replacement::Independent || shown == incoming ||
            (self.replacement == Replacement::Retry && shown.is_none() && incoming == self.appearance)
    }

    fn fits_live(self, incoming: u32) -> bool {
        u64::from(self.shown_bytes) + u64::from(incoming) <= LIVE_BITMAP_BYTES
    }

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
        if bitmap.page_index() != self.request.page || bitmap.region().is_some()
            || bitmap.page_metrics() != self.metrics || bitmap.size() != self.size { return None; }
        self.charge(bitmap.allocation_bytes())
    }

    fn charge(self, bytes: u32) -> Option<Candidate> {
        let min = u64::from(self.size.width()) * u64::from(self.size.height()) * 4;
        (self.request.fits_live(bytes) && (min..=RasterSize::MAX_RETAINED_ARGB_BYTES).contains(&u64::from(bytes)))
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

#[cfg(feature = "external-pdf-zoom")]
pub(super) enum ReflowBase { Waiting, Ready(super::pdf_zoom::ZoomSource), Lost }

#[derive(Clone, Copy)]
enum Load { Needed, Refit, RetryRequested, Pending(BaseRequest), Ready, Failed(&'static str, Option<ActionId>) }

pub(super) struct PdfPage<I = AndroidBitmap> {
    document: Ticket,
    pub(super) home_back: Option<std::num::NonZeroU32>,
    pub(super) home: ActionId,
    count: u32,
    pager_base: u32,
    mounted_recovery: std::cell::Cell<u8>,
    target: u32,
    generation: u64,
    appearance: Option<PdfPaperInk>,
    document_appearance: Option<crate::appearance::DocumentAppearance>,
    layout: ReaderLayout,
    rasters: ReaderRasters,
    load: Load,
    shown: Option<PreparedBase<I>>,
    // Only the last shown adjacent page, never speculative. Empty during worker raster work.
    neighbor: Option<PreparedBase<I>>,
}

impl<I> PdfPage<I> {
    pub(super) fn new(document: Ticket, scope: RenderScope, page_count: u32) -> Result<Self, &'static str> {
        if !(1..=i32::MAX as u32).contains(&page_count) { return Err("The PDF has no readable page."); }
        Ok(Self {
            document, home_back: None, home: super::document_home_action()?, count: page_count,
            pager_base: if page_count > 1 { reserve_actions(&NEXT_ACTION, 2).map_or(DISABLED_PAGER, |id| id.0) } else { DISABLED_PAGER },
            mounted_recovery: Default::default(),
            target: 0, generation: 0, appearance: None, document_appearance: None,
            layout: ReaderLayout::new(0, 0, 1.0),
            rasters: ReaderRasters::open(scope, 0), load: Load::Needed, shown: None, neighbor: None,
        })
    }

    pub(super) fn set_document_appearance(&mut self, value: Option<crate::appearance::DocumentAppearance>) {
        self.document_appearance = value;
    }

    fn requested_appearance(&self, system_dark: Option<bool>) -> Option<PdfPaperInk> {
        let (paper, ink, roughness) = self.document_appearance?.pdf_roles(system_dark)?;
        PdfPaperInk::new(paper, ink, roughness)
    }

    pub(super) fn appearance_changes(&self, system_dark: Option<bool>) -> bool {
        self.requested_appearance(system_dark) != self.appearance
    }

    pub(super) fn apply_system_dark(&mut self, system_dark: Option<bool>) {
        self.set_appearance(self.requested_appearance(system_dark));
    }

    pub(super) fn set_appearance(&mut self, appearance: Option<PdfPaperInk>) {
        if self.appearance == appearance { return; }
        self.drop_neighbor();
        self.generation = self.generation.checked_add(1).expect("PDF appearance generation exhausted");
        self.appearance = appearance;
        if let Load::Pending(request) = self.load {
            self.rasters.cancel_base(request.ticket);
            // Keep the occupied worker slot until its original discard/error arrives.
        } else { self.load = Load::Needed; }
    }

    fn visible(&self) -> Option<&PreparedBase<I>> {
        self.shown.as_ref().filter(|base| base.candidate.request().appearance == self.appearance)
    }

    #[cfg(test)]
    pub(super) fn set_viewport(&mut self, width: i32, height: i32, density: f32) {
        self.configure_viewport(width, height, density, 1.0);
    }

    pub(super) fn configure_viewport(&mut self, width: i32, height: i32, density: f32, font: f32) -> bool {
        let layout = ReaderLayout::for_pdf(width, height, density, font, self.count);
        let changed = layout.body_size() != self.layout.body_size();
        if changed {
            self.drop_neighbor();
            self.generation = self.generation.checked_add(1).expect("PDF viewport generation exhausted");
            // Only an undispatched, size-only replacement can disappear here.
            // Keep pending work, explicit Retry and page/palette changes independent.
            if matches!(self.load, Load::Ready | Load::Refit) {
                self.load = if self.shown_fits(layout.body_size()) { Load::Ready } else { Load::Refit };
            }
        }
        self.layout = layout;
        changed
    }

    // Only an installed, still-shown whole page can remain Ready. Its immutable
    // receipt stays in its original generation; hit/preflight stay strict.
    fn shown_fits(&self, body: (i32, i32)) -> bool {
        let Some(shown) = &self.shown else { return false };
        let plan = shown.candidate.plan;
        let r = plan.request;
        if r.document != self.document || r.page != self.target || r.appearance != self.appearance || self.rasters.base(r.page) != Some(r.ticket) {
            return false;
        }
        let extent = |body| aspect_fit(plan.metrics, body)
            .map(|fit| (fit.right - fit.left, fit.bottom - fit.top));
        let Some((w, h)) = extent(body) else { return false };
        if extent(r.body) != Some((w, h)) { return false; }
        let width = (w as u32).min(RasterSize::WHOLE_MAX_WIDTH);
        width == plan.width && RasterPlan::whole(plan.metrics, width).is_ok_and(|p| p.size() == plan.size)
    }

    /// Only the admitted ordinary whole-page receipt can seed discrete detail.
    /// A same-fit translation can keep the original receipt while advancing the
    /// current viewport epoch. Do not relabel the base ticket as that epoch.
    #[cfg(feature = "external-pdf-zoom")]
    pub(super) fn zoom_source(&self) -> Option<super::pdf_zoom::ZoomSource> {
        let body = self.layout.body_size();
        if !matches!(self.load, Load::Ready) || !self.shown_fits(body) { return None; }
        let base = self.shown.as_ref()?;
        let plan = base.candidate.plan;
        let r = plan.request;
        let fit = aspect_fit(plan.metrics, body)?;
        Some(super::pdf_zoom::ZoomSource {
            document: r.document, base: r.ticket, page: r.page, epoch: self.generation,
            metrics: plan.metrics, base_size: plan.size, base_bytes: base.candidate.bytes,
            fit: (fit.right - fit.left, fit.bottom - fit.top),
        })
    }

    /// Is this the original fit, its direct size-only successor, or the wait
    /// between the two? Never follow page navigation, an explicit Retry, an
    /// appearance change, or a same-title document through a camera checkpoint.
    #[cfg(feature = "external-pdf-zoom")]
    pub(super) fn reflow_base(&self, old: super::pdf_zoom::ZoomSource) -> ReflowBase {
        use ReflowBase::*;
        let Some(shown) = self.visible() else { return Lost };
        let plan = shown.candidate.plan;
        let r = plan.request;
        if self.document != old.document || self.target != old.page || r.page != old.page
            || self.generation < old.epoch || plan.metrics != old.metrics { return Lost; }
        if let Some(current) = self.zoom_source() {
            let same = current == (super::pdf_zoom::ZoomSource { epoch: current.epoch, ..old });
            let successor = current.epoch > old.epoch && r.replacement == Replacement::Refit
                && r.shown_ticket == Some(old.base) && r.shown_bytes == old.base_bytes;
            return if same || successor { Ready(current) } else { Lost };
        }
        if self.generation <= old.epoch
            || r.ticket != old.base || plan.size != old.base_size
            || shown.candidate.bytes != old.base_bytes { return Lost; }
        match self.load {
            Load::Refit => Waiting,
            Load::Pending(next) if next.replacement == Replacement::Refit
                && self.rasters.base_completion_current(next.ticket)
                && next.document == old.document && next.page == old.page
                && next.shown_ticket == Some(old.base) && next.appearance == self.appearance => Waiting,
            _ => Lost,
        }
    }

    /// Release only the optional adjacent cache lease before detail demand.
    #[cfg(feature = "external-pdf-zoom")]
    pub(super) fn release_zoom_neighbor(&mut self) { self.drop_neighbor(); }

    pub(super) fn pager_actions(&self) -> [ActionId; 2] {
        [ActionId(self.pager_base), ActionId(self.pager_base + 1)]
    }

    fn destination(&self, action: ActionId) -> Option<u32> {
        if self.pager_base == DISABLED_PAGER { return None; }
        let [previous, next] = self.pager_actions();
        match action {
            id if id == previous => self.target.checked_sub(1),
            id if id == next && self.target + 1 < self.count => Some(self.target + 1),
            _ => None,
        }
    }

    fn retry_action(&self) -> Option<ActionId> {
        match self.load { Load::Failed(_, action) => action, _ => None }
    }

    fn recovery_bit(&self, action: ActionId) -> u8 {
        let [previous, next] = self.pager_actions();
        if Some(action) == self.retry_action() { 1 }
        else if action == previous { 2 }
        else if action == next { 4 }
        else if action == self.home { 8 }
        else { 0 }
    }

    pub(super) fn clear_recovery_actions(&self) { self.mounted_recovery.set(0); }

    pub(super) fn confirm_recovery_frame(&self, root: &Node<'_>) {
        fn visible<I>(page: &PdfPage<I>, n: &Node<'_>) -> u8 {
            if n.bounds.left >= n.bounds.right || n.bounds.top >= n.bounds.bottom { return 0; }
            match &n.content {
                Content::Frame { children } | Content::PassThroughFrame { children } =>
                    children.iter().fold(0, |mask, child| mask | visible(page, child)),
                c => c.button_action().filter(|(_, on)| *on).map_or(0, |(id, _)| page.recovery_bit(id)),
            }
        }
        self.mounted_recovery.set(visible(self, root));
    }

    pub(super) fn recovery_allows(&self, action: ActionId) -> bool {
        !self.is_failed() || self.mounted_recovery.get() & self.recovery_bit(action) != 0
    }

    pub(super) fn navigate_from_host(&mut self, action: ActionId) -> bool {
        self.recovery_allows(action) && self.navigate(action)
    }

    pub(super) fn navigate(&mut self, action: ActionId) -> bool {
        if self.retry_action() == Some(action) {
            self.load = Load::RetryRequested;
            return true;
        }
        let Some(page) = self.destination(action) else { return false };
        match self.load {
            // A -> B -> A must not revive a cancelled page ticket.
            Load::Pending(r) => self.rasters.cancel_base(r.ticket),
            Load::Failed(..) | Load::Needed | Load::Refit | Load::RetryRequested if self.rasters.base(self.target).is_none() => self.rasters.evict(self.target),
            _ => {}
        }
        self.target = page;
        if !matches!(self.load, Load::Pending(_)) { self.load = Load::Needed; }
        true
    }

    fn same_viewport(&self, r: BaseRequest) -> bool {
        r.document == self.document && r.generation == self.generation && r.body == self.layout.body_size()
            && r.appearance == self.appearance
    }

    fn wanted(&self, r: BaseRequest) -> bool {
        r.page == self.target && self.same_viewport(r)
    }

    fn hit(&self, base: &PreparedBase<I>) -> bool {
        let r = base.candidate.request();
        self.wanted(r) && self.rasters.base(r.page) == Some(r.ticket)
    }

    fn shown_bytes(&self) -> u32 {
        self.shown.as_ref().map_or(0, |base| base.candidate.bytes)
    }

    fn shown_ticket(&self) -> Option<BaseTicket> {
        self.shown.as_ref().map(|base| base.candidate.request().ticket)
    }

    fn shown_page(&self) -> Option<u32> {
        self.visible().map(|base| base.candidate.request().page)
    }

    fn drop_neighbor(&mut self) {
        if let Some(old) = self.neighbor.take() {
            self.rasters.evict(old.candidate.request().page);
        }
    }

    pub(super) fn take_request(&mut self) -> Option<BaseRequest> {
        let body = self.layout.body_size();
        if !matches!(self.load, Load::Needed | Load::Refit | Load::RetryRequested) || body.0 <= 0 || body.1 <= 0 { return None; }
        if self.shown.as_ref().is_some_and(|base| self.hit(base)) {
            self.load = Load::Ready;
            return None;
        }
        if self.neighbor.as_ref().is_some_and(|base| self.hit(base)) {
            std::mem::swap(&mut self.shown, &mut self.neighbor);
            self.load = Load::Ready;
            return None;
        }
        // Reserve the entire existing worker bitmap allowance on a miss. Keep the
        // visible lease until installation; never retain a third app-owned raster.
        self.drop_neighbor();
        // The worker checks the effective source of this exact displayed ticket. An
        // explicit retry may recover an authored fallback, never downgrade styled pixels.
        let replacement = if self.shown_page() != Some(self.target) { Replacement::Independent }
            else if matches!(self.load, Load::RetryRequested) { Replacement::Retry }
            else if matches!(self.load, Load::Refit) { Replacement::Refit }
            else { Replacement::Preserve };
        let r = BaseRequest {
            document: self.document, ticket: self.rasters.begin_base(self.target)?,
            page: self.target, body, generation: self.generation, appearance: self.appearance, shown_bytes: self.shown_bytes(),
            shown_ticket: self.shown_ticket(), replacement,
        };
        self.load = Load::Pending(r);
        Some(r)
    }

    fn admissible(&self, r: BaseRequest) -> bool {
        self.wanted(r) && r.shown_bytes == self.shown_bytes()
            && r.shown_ticket == self.shown_ticket() && self.rasters.base_completion_current(r.ticket)
    }

    // B was dispatched for a different fit. If the window has returned to A,
    // only the already installed A can be ready, never B's late pixels. A page
    // or palette change cancels the pending ticket even on a round trip.
    fn superseded_refit(&self, r: BaseRequest) -> bool {
        r.replacement == Replacement::Refit && r.generation < self.generation
            && r.shown_ticket == self.shown_ticket() && self.rasters.base_completion_current(r.ticket)
            && !self.shown_fits(r.body)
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
            let refit = self.superseded_refit(r);
            self.rasters.cancel_base(r.ticket);
            if self.rasters.base(r.page).is_none() { self.rasters.evict(r.page); }
            self.load = if !refit { Load::Needed }
                else if self.shown_fits(self.layout.body_size()) { Load::Ready }
                else { Load::Refit };
            return Completion::Stale;
        }
        let prepared = match result {
            Ok(base) => base,
            Err((_, reason)) => {
                self.clear_recovery_actions();
                self.load = Load::Failed(reason, reserve_actions(&NEXT_ACTION, 1));
                return Completion::Failed;
            }
        };
        let bytes = u64::from(prepared.candidate.bytes);
        if let Some(old) = self.shown.replace(prepared) {
            let prior = old.candidate.request();
            if prior.page.abs_diff(r.page) == 1 && self.same_viewport(prior)
                && self.rasters.base(prior.page) == Some(prior.ticket)
                && bytes + u64::from(old.candidate.bytes) <= RasterSize::MAX_RETAINED_ARGB_BYTES
            {
                self.neighbor = Some(old);
            } else if prior.page != r.page {
                self.rasters.evict(prior.page);
            }
        }
        self.load = Load::Ready;
        Completion::Installed
    }
}

impl PdfPage {
    pub(super) fn with_node<R>(&self, bounds: IRect, density: f32, font_scale: f32,
        submit: impl FnOnce(&Node<'_>) -> R,
    ) -> R {
        self.with_preview(bounds, density, font_scale, Node::android_bitmap, submit)
    }
}

impl<I> PdfPage<I> {
    pub(super) fn is_failed(&self) -> bool { matches!(self.load, Load::Failed(..)) }

    fn with_preview<'a, R>(&'a self, bounds: IRect, density: f32, font_scale: f32,
        image_node: impl FnOnce(IRect, &'a I) -> Node<'a>,
        submit: impl FnOnce(&Node<'_>) -> R,
    ) -> R {
        let back = self.home;
        let (width, height) = self.layout.body_size();
        let retry = self.retry_action();
        let page = self.target + 1;
        let shown = self.shown_page();
        let size = ErrorSizing::new(density, font_scale, page);
        let visible = self.visible();
        let fit = |body_height| visible.and_then(|base| {
            Some((aspect_fit(base.candidate.plan.metrics, (width, body_height))?, &base.image))
        });
        let full = fit(height);
        // A failed replacement is still the same visible page. Do not shrink
        // it to make room for Retry. Never pin a different page's action to it.
        let corner = retry.filter(|_| shown == Some(self.target))
            .and_then(|_| size.page_corner(full?.0));
        let (placed, retry_bounds) = match (retry, corner) {
            (_, Some(corner)) => (full, corner),
            (Some(_), None) => {
                let row = size.retry_height().min(if visible.is_some() { height / 2 + height % 2 } else { height });
                let bottom = height - row;
                // A separate Retry target does not own the displayed page. Spend
                // its lower margin first; move or shrink only what the row covers.
                let placed = full.and_then(|(rect, image)| {
                    let overlap = (rect.bottom - bottom).max(0);
                    if overlap <= rect.top {
                        Some((IRect::new(rect.left, rect.top - overlap, rect.right, rect.bottom - overlap), image))
                    } else { fit(bottom) }
                });
                (placed, IRect::new(0, bottom, width, height))
            }
            (None, _) => (full, IRect::new(0, 0, 0, 0)),
        };
        let name = retry.map(|_| format!("Retry page {page}"));
        let name = name.as_deref().unwrap_or("Retry page");
        let scope = if self.is_failed() && (placed.is_none() || shown == Some(self.target)) {
            "PDF".into()
        } else { format!("PDF · Page {} of {}", shown.unwrap_or(self.target) + 1, self.count) };
        let status = match self.load {
            Load::Ready => String::new(),
            Load::Failed(reason, _) if shown == Some(self.target) => format!("Page {page}: Detail unavailable. {reason}"),
            Load::Failed(reason, _) => format!("Could not load page {page}: {reason}"),
            Load::Pending(r) if self.wanted(r) => format!("Loading page {page}…"),
            _ => format!("Waiting for page {page}."),
        };
        let [previous_id, next_id] = self.pager_actions();
        let pager = |label, action: ActionId| ReaderAction {
            label, action: action.0, enabled: self.destination(action).is_some(),
        };
        let text = ReaderText { scope: &scope, status: &status, body: "" };
        let actions = ReaderActions {
            back: ReaderAction { label: "Back", action: back.0, enabled: true },
            paging: Some(ReaderPaging { previous: pager("Previous", previous_id), next: pager("Next", next_id) }),
        };
        if self.is_failed() {
            // Inspect the actual shared ReaderLayout slots, not reconstructed
            // header/footer math. This probe never calls the image factory.
            let stock_fits = (retry.is_none() || size.fits_retry(retry_bounds))
                && self.layout.with_body_node(text, actions, ReaderPalette::Inherit,
                    |bounds, _| ui!(frame(bounds, None) {}), |root| {
                        let Content::Frame { children } = &root.content else { return false; };
                        let [back, title, notice, _, previous, next] = *children else { return false; };
                        size.fits_back(back.bounds) && size.fits_text(title.bounds, &scope)
                            && size.fits_text(notice.bounds, &status)
                            && (self.destination(previous_id).is_none() || size.fits_action(previous.bounds))
                            && (self.destination(next_id).is_none() || size.fits_action(next.bounds))
                    });
            if !stock_fits {
                return self.with_compact_error(bounds, size, &status, retry.map(|id| (id, name)), image_node, submit);
            }
        }
        let leaf = placed.map(|(fit, image)| image_node(fit, image));
        // Keep the same declaration shape when this bitmap survives a failed
        // replacement. The zero-sized pass-through hides the dormant native target.
        let b = retry_bounds;
        let button = ui!(button(IRect::new(0, 0, b.right-b.left, b.bottom-b.top), None,
            name, retry.unwrap_or(ActionId(0)), retry.is_some()));
        let slot = Node { bounds: b, background: None,
            content: Content::PassThroughFrame { children: std::slice::from_ref(&button) } };
        let both;
        let children = if let Some(image) = leaf {
            both = [image, slot]; &both[..]
        } else { std::slice::from_ref(&slot) };
        // Keep the same status widget on ordinary Fit frames, including an empty
        // Ready status. A render failure must not drop the live failure reason
        // merely because Back, the pager and Retry fit their normal slots.
        self.layout.with_status_and_body(text, actions, ReaderPalette::Inherit, |text| {
            #[cfg(feature = "managed-document-editor")]
            { Content::AndroidPoliteStatus { text } }
            #[cfg(not(feature = "managed-document-editor"))]
            { Content::Text { text } }
        },
            |bounds, _| ui!(frame(bounds, None, children)), submit)
    }

    fn with_compact_error<'a, R>(&'a self, bounds: IRect, size: ErrorSizing, status: &str,
        retry: Option<(ActionId, &str)>, image_node: impl FnOnce(IRect, &'a I) -> Node<'a>,
        submit: impl FnOnce(&Node<'_>) -> R,
    ) -> R {
        let [previous_id, next_id] = self.pager_actions();
        let previous_enabled = self.destination(previous_id).is_some();
        let next_enabled = self.destination(next_id).is_some();
        let layout = ErrorLayout::new(bounds, size, status, retry.is_some(), [previous_enabled, next_enabled]);
        let button = |slot: IRect, label, action, enabled| ui!(button(slot, None, label, action, enabled));
        const EMPTY: IRect = IRect::new(0, 0, 0, 0);
        let local = |r: IRect| IRect::new(0, 0, r.right - r.left, r.bottom - r.top);
        let slot = |r, children| Node { bounds: r, background: None, content: Content::PassThroughFrame { children } };
        // Hiding Retry must not replace a still-focused Back. Keep the native child
        // in a collapsed pass-through slot with no enabled action until it fits again.
        let retry_bounds = layout.retry.unwrap_or(EMPTY);
        let retry_visible = layout.retry.is_some();
        #[cfg(feature = "managed-document-editor")]
        let (description, back_presentation, retry_presentation);
        #[cfg(feature = "managed-document-editor")]
        let (back, again) = {
            use native_ui::dsl::ControlPresentation;
            let retry_label = retry.filter(|_| retry_visible).map(|(_, label)| label);
            description = (layout.notice.map(|(_, text)| text) != Some(status) && layout.back.is_some())
                .then(|| format!("{}. {status}", retry_label.unwrap_or("Back")));
            let named = |caption, name, id, enabled| ControlPresentation::named_button(caption, name, id, enabled)
                .expect("app-owned recovery caption and reason");
            let back_name = description.as_deref().filter(|_| !retry_visible).unwrap_or("Back");
            back_presentation = named("Back", back_name, self.home, true);
            retry_presentation = retry.map(|(id, caption)|
                named(caption, description.as_deref().filter(|_| retry_visible).unwrap_or(caption), id, retry_visible));
            (layout.back.map(|r| Node::presented(r, None, &back_presentation)),
             retry_presentation.as_ref().map(|p| Node::presented(local(retry_bounds), None, p)))
        };
        #[cfg(not(feature = "managed-document-editor"))]
        let (back, again) = (layout.back.map(|r| button(r, "Back", self.home, true)),
            retry.map(|(id, label)| button(local(retry_bounds), label, id, retry_visible)));
        // The notice can move above, between or below the controls, or disappear.
        // Keep its native child position. Reordering it replaces even a focused
        // Retry that still fits. An empty pass-through hides the text from Android.
        let (notice, label) = layout.notice.unwrap_or((EMPTY, ""));
        // Keep one live TextView as the notice shortens, disappears, or returns.
        // When hidden, the slot is invisible and only the action names the reason.
        #[cfg(feature = "managed-document-editor")]
        let text = Node { bounds: local(notice), background: None,
            content: Content::AndroidPoliteStatus { text: label } };
        #[cfg(not(feature = "managed-document-editor"))]
        let text = ui!(text(local(notice), None, label));
        let primary = [back, Some(slot(notice, std::slice::from_ref(&text))),
            again.as_ref().map(|b| slot(retry_bounds, std::slice::from_ref(b)))];
        let [previous, next] = layout.pager.map(|r| r.unwrap_or(EMPTY));
        let pager_button = |r, name, id, enabled| {
            button(local(r), name, if enabled { id } else { ActionId(0) }, enabled)
        };
        let prev_button = pager_button(previous, "Previous", previous_id, layout.pager[0].is_some() && previous_enabled);
        let next_button = pager_button(next, "Next", next_id, layout.pager[1].is_some() && next_enabled);
        let pager = (previous_enabled || next_enabled).then(|| [
            slot(previous, std::slice::from_ref(&prev_button)), slot(next, std::slice::from_ref(&next_button)),
        ]);
        // Spend only space left by the notice and recovery/navigation targets.
        // A previous page's bitmap cannot illustrate the failed page.
        let preview = self.visible().filter(|base| base.candidate.request().page == self.target)
            .and_then(|base| {
                let mut top = layout.notice?.0.bottom;
                for slot in [layout.back, layout.retry].into_iter().flatten() { top = top.max(slot.bottom); }
                let bottom = layout.pager.iter().flatten().map(|slot| slot.top).min().unwrap_or(bounds.bottom);
                let extent = (bounds.right.checked_sub(bounds.left)?, bottom.checked_sub(top)?);
                let fit = aspect_fit(base.candidate.plan.metrics, extent)?;
                Some(image_node(IRect::new(bounds.left + fit.left, top + fit.top,
                    bounds.left + fit.right, top + fit.bottom), &base.image))
            });
        let mut nodes: [Node<'_>; 6] = std::array::from_fn(|_| ui!(frame(EMPTY, None) {}));
        let mut len = 0;
        for node in primary.into_iter().flatten().chain(pager.into_iter().flatten()).chain(preview) {
            nodes[len] = node;
            len += 1;
        }
        submit(&ui!(frame(bounds, None, &nodes[..len])))
    }
}

fn aspect_fit(page: PageMetrics, viewport: (i32, i32)) -> Option<IRect> {
    smallthingz_native_ui::alldoc::aspect_fit((page.width_points(), page.height_points()), viewport)
}

#[cfg(all(test, feature = "external-pdf-zoom"))]
pub(super) use tests::adjacent_office_pair;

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
        plan.charge((plan.size.pixel_count() * 4) as u32).unwrap()
    }

    // An identifiable payload exercises the same owner-side swap without an Android VM.
    fn prepared(r: BaseRequest, image: u8) -> PreparedBase<u8> {
        PreparedBase { candidate: candidate(r), image }
    }

    fn ink(dark: bool) -> Option<PdfPaperInk> {
        PdfPaperInk::new(if dark { [0; 3] } else { [255; 3] }, if dark { [238; 3] } else { [32; 3] }, 0)
    }

    #[test]
    fn saved_original_and_unavailable_snapshot_do_not_guess_system_appearance() {
        use crate::appearance::{DocumentAppearance, ReadingMode};
        for settings in [None, Some(DocumentAppearance { mode: ReadingMode::Original, ..Default::default() })] {
            let mut page = reader();
            page.set_document_appearance(settings);
            page.apply_system_dark(Some(true));
            let request = page.take_request().unwrap();
            assert_eq!(request.appearance, None);
            assert!(!page.appearance_changes(Some(false)));
            assert!(!page.appearance_changes(None));
        }
        let mut page = reader();
        page.set_document_appearance(Some(DocumentAppearance::default()));
        page.apply_system_dark(None);
        assert!(page.appearance_changes(Some(true)));
    }

    #[test]
    fn theme_change_hides_old_pixels_and_waits_for_the_original_worker_reply() {
        let mut page = reader();
        page.set_appearance(ink(false));
        let installed = install_adjacent(&mut page, 0, 7);
        assert!(page.visible().is_some());
        page.set_appearance(ink(true));
        assert!(page.visible().is_none());
        let dark = page.take_request().unwrap();
        assert_eq!(dark.appearance, ink(true));
        assert_eq!(dark.shown_ticket, Some(installed.ticket));
        page.set_appearance(ink(false));
        assert!(page.take_request().is_none()); // dark still occupies the original worker
        assert!(page.preflight(candidate(dark)).is_none());
        assert_eq!(page.finish_idle(Ok(prepared(dark, 99))), Completion::Stale);
        let current = page.take_request().unwrap();
        assert_ne!(current.ticket, dark.ticket);
        assert_eq!(page.finish_idle(Err((dark, "late old error"))), Completion::Stale);
        assert!(page.take_request().is_none());
        assert_eq!(page.finish_idle(Ok(prepared(current, 11))), Completion::Installed);
        assert_eq!(page.finish_idle(Ok(prepared(dark, 98))), Completion::Stale);
        assert_eq!(page.visible().unwrap().image, 11);
    }

    #[test]
    fn identical_theme_is_noop_but_withdrawal_drops_adjacent_cache_identity() {
        let mut page = reader();
        page.set_appearance(ink(true));
        let first = install_adjacent(&mut page, 0, 1);
        assert!(page.navigate(page.pager_actions()[1]));
        let second = install_adjacent(&mut page, 1, 2);
        page.set_appearance(ink(true));
        assert!(page.take_request().is_none());
        assert_eq!(page.visible().unwrap().candidate.request(), second);
        assert!(page.neighbor.is_some());
        page.set_appearance(None); // unknown config is not a guessed light palette
        assert!(page.visible().is_none());
        assert!(page.neighbor.is_none());
        assert_eq!(page.rasters.base(first.page), None);
        let authored = page.take_request().unwrap();
        assert_eq!(authored.appearance, None);
        assert_ne!(authored.ticket, second.ticket);
    }

    #[cfg(feature = "external-pdf-zoom")]
    #[test]
    fn changed_theme_withdraws_detail_source_even_at_identical_geometry() {
        let mut page = reader();
        page.set_appearance(ink(false));
        install_adjacent(&mut page, 0, 3);
        let source = page.zoom_source().unwrap();
        page.set_appearance(ink(true));
        assert!(page.zoom_source().is_none());
        install_adjacent(&mut page, 0, 4);
        let replacement = page.zoom_source().unwrap();
        assert_ne!(replacement.epoch, source.epoch);
        assert_ne!(replacement.base, source.base);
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

    // All three MediaBoxes of the checked-in office/office-guide.pdf are 600 x 800 pt.
    fn office_base(r: BaseRequest, image: u8) -> PreparedBase<u8> {
        let plan = r.plan(PageMetrics::new(600, 800).unwrap()).unwrap();
        PreparedBase { candidate: plan.charge((plan.size.pixel_count() * 4) as u32).unwrap(), image }
    }

    #[cfg(feature = "external-pdf-zoom")]
    pub(in crate::external_picker) fn adjacent_office_pair() -> (PdfPage<u8>, BaseRequest, BaseRequest) {
        let mut page = reader();
        let a = page.take_request().unwrap();
        assert_eq!(page.finish_idle(Ok(office_base(a, 1))), Completion::Installed);
        assert!(page.navigate(page.pager_actions()[1]));
        let b = page.take_request().unwrap();
        assert_eq!(page.finish_idle(Ok(office_base(b, 2))), Completion::Installed);
        assert!(page.neighbor.is_some());
        (page, a, b)
    }

    #[cfg(feature = "external-pdf-zoom")]
    #[test]
    fn reflow_waits_for_the_last_same_page_replacement_not_a_superseded_raster() {
        let (mut page, _, _) = adjacent_office_pair();
        let old = page.zoom_source().unwrap();
        page.set_viewport(1144, 1192, 2.0);
        assert!(matches!(page.reflow_base(old), ReflowBase::Waiting));
        let stale = page.take_request().unwrap();
        page.set_viewport(1144, 1292, 2.0);
        assert!(matches!(page.reflow_base(old), ReflowBase::Waiting));
        let first = office_base(stale, 3);
        assert!(page.preflight(first.candidate).is_none());
        assert_eq!(page.finish_idle(Err((stale, "superseded"))), Completion::Stale);
        let next = page.take_request().unwrap();
        let prepared = office_base(next, 4);
        assert!(page.preflight(prepared.candidate).is_some());
        assert_eq!(page.finish_idle(Ok(prepared)), Completion::Installed);
        let ReflowBase::Ready(now) = page.reflow_base(old) else { panic!("replacement not admitted") };
        assert_eq!((now.base, now.page, now.fit), (next.ticket, old.page, (600,800)));
        assert_ne!(old.base, now.base);
    }

    #[cfg(feature = "external-pdf-zoom")]
    #[test]
    fn page_change_palette_and_explicit_retry_invalidate_the_saved_zoom() {
        for change in ["page", "palette", "retry"] {
            let (mut page, _, _) = adjacent_office_pair();
            let old = page.zoom_source().unwrap();
            page.set_viewport(1144, 1292, 2.0);
            let req = page.take_request().unwrap();
            match change {
                "page" => assert!(page.navigate(page.pager_actions()[0])),
                "palette" => page.set_appearance(ink(true)),
                _ => {
                    assert_eq!(page.finish_idle(Err((req, "page unavailable"))), Completion::Failed);
                    assert!(matches!(page.reflow_base(old), ReflowBase::Lost));
                    assert!(page.navigate(page.retry_action().unwrap()));
                    let retry = page.take_request().unwrap();
                    assert_eq!(page.finish_idle(Ok(office_base(retry, 3))), Completion::Installed);
                }
            }
            assert!(matches!(page.reflow_base(old), ReflowBase::Lost), "{change}");
        }
    }

    #[cfg(feature = "external-pdf-zoom")]
    #[test]
    fn unmeasured_checkpoint_waits_only_for_the_same_size_only_replacement() {
        for (change, dispatch) in [("size", false), ("size", true), ("page", false),
            ("page", true), ("palette", false), ("palette", true)] {
            let (mut page, _, _) = adjacent_office_pair();
            let old = page.zoom_source().unwrap();
            page.set_viewport(1144, 1292, 2.0);
            let pending = dispatch.then(|| page.take_request().unwrap());
            page.set_viewport(0, 0, 2.0);
            match change {
                "page" => {
                    assert!(page.navigate(page.pager_actions()[0]));
                    assert!(page.navigate(page.pager_actions()[1]));
                }
                "palette" => { page.set_appearance(ink(true)); page.set_appearance(None); }
                _ => {}
            }
            assert_eq!(matches!(page.reflow_base(old), ReflowBase::Waiting), change == "size");
            if let Some(r) = pending {
                assert_eq!(page.finish_idle(Err((r, "obsolete size"))), Completion::Stale);
            }
            assert!(page.take_request().is_none());
            assert_eq!(matches!(page.reflow_base(old), ReflowBase::Waiting), change == "size");
            page.set_viewport(1144, 1092, 2.0);
            if change == "size" {
                let ReflowBase::Ready(now) = page.reflow_base(old) else { panic!("lost installed base") };
                assert_eq!(now.base, old.base);
                assert!(now.epoch > old.epoch);
            } else {
                let fresh = page.take_request().unwrap();
                assert!(matches!(page.reflow_base(old), ReflowBase::Lost));
                assert_eq!(page.finish_idle(Ok(office_base(fresh, 9))), Completion::Installed);
                assert!(matches!(page.reflow_base(old), ReflowBase::Lost));
            }
        }
    }

    #[cfg(feature = "external-pdf-zoom")]
    #[test]
    fn zoom_source_admits_only_ready_whole_receipt_and_preserves_current_epoch() {
        let mut page = reader();
        assert!(page.zoom_source().is_none());
        let a = page.take_request().unwrap();
        assert_eq!(page.finish_idle(Ok(office_base(a, 1))), Completion::Installed);
        assert!(page.navigate(page.pager_actions()[1]));
        let b = page.take_request().unwrap();
        assert!(page.zoom_source().is_none());
        assert_eq!(page.finish_idle(Ok(office_base(b, 2))), Completion::Installed);
        let ready = page.zoom_source().unwrap();
        assert_eq!((ready.document, ready.base, ready.page, ready.fit), (b.document, b.ticket, 1, (450, 600)));
        assert!(page.neighbor.is_some());
        page.release_zoom_neighbor();
        assert!(page.neighbor.is_none());
        assert_eq!(page.zoom_source(), Some(ready));
        assert_displayed(&page, b, 2);

        page.set_viewport(1208, 1092, 2.0);
        let translated = page.zoom_source().unwrap();
        assert_eq!((translated.base, translated.fit, translated.base_bytes), (ready.base, ready.fit, ready.base_bytes));
        assert!(translated.epoch > ready.epoch);
        assert!(page.take_request().is_none());
        page.set_viewport(1208, 942, 2.0);
        assert!(page.zoom_source().is_none());
        assert_displayed(&page, b, 2);
    }

    // A demand pump like Flow::viewport: count real requests, installing a
    // verified-size opaque token for each. Shared verbatim with the preimage control.
    fn office_resize_work<const N: usize>(changes: [(i32, i32, f32); N]) -> [bool; N] {
        let mut page = reader();
        changes.map(|(w, h, d)| {
            page.set_viewport(w, h, d);
            let Some(r) = page.take_request() else { return false };
            let base = office_base(r, 7);
            assert!(page.preflight(base.candidate).is_some());
            assert_eq!(page.finish_idle(Ok(base)), Completion::Installed);
            true
        })
    }

    #[test]
    fn shown_fit_letterbox_work_and_changed_extent() {
        // At density 2 the body heights are 600 and 601. A one-pixel
        // increase keeps the nominal raster width 450 but changes the fit.
        assert_eq!(office_resize_work([
            (1144, 1092, 2.0), (1208, 1092, 2.0), (1240, 1092, 2.0),
            (1240, 1093, 2.0), (1240, 1092, 2.0),
        ]), [true, false, false, true, true]);
        // Both whole raster plans are capped to the same size. An actual
        // screen fit change still requires a fresh render.
        let capped = [(6000, 30000, 10.0), (6300, 30000, 10.0)];
        let [a, b] = capped.map(|(w, h, d)| {
            let mut cold = reader();
            cold.set_viewport(w, h, d);
            office_base(cold.take_request().unwrap(), 0).candidate.plan
        });
        assert_eq!((a.width, b.width), (RasterSize::WHOLE_MAX_WIDTH, RasterSize::WHOLE_MAX_WIDTH));
        assert_eq!(a.size, b.size);
        assert_eq!(office_resize_work(capped), [true, true]);
    }

    #[test]
    fn shown_fit_keeps_only_the_installed_receipt_and_drops_neighbor() {
        let mut page = reader();
        let old = page.take_request().unwrap();
        assert_eq!(page.finish_idle(Ok(office_base(old, 11))), Completion::Installed);
        assert!(page.navigate(page.pager_actions()[1]));
        let r = page.take_request().unwrap();
        let base = office_base(r, 22);
        let original = base.candidate;
        assert_eq!(page.finish_idle(Ok(base)), Completion::Installed);
        assert!(page.neighbor.is_some());
        let fit = |body| aspect_fit(original.plan.metrics, body).unwrap();
        let before = fit(r.body);
        page.set_viewport(1208, 1092, 2.0);
        let after = fit(page.layout.body_size());
        assert_ne!(before.left, after.left);
        assert_eq!((after.right - after.left, after.bottom - after.top), (450, 600));
        assert!(page.generation > r.generation);
        assert!(page.take_request().is_none());
        assert_displayed(&page, r, 22);
        assert_eq!(page.shown.as_ref().unwrap().candidate, original);
        assert!(page.neighbor.is_none());
        assert_eq!(page.rasters.base(old.page), None);
        assert!(page.preflight(original).is_none());
        assert_eq!(page.finish_idle(Ok(office_base(r, 99))), Completion::Stale);

        // A genuinely different fit still needs a fresh worker ticket.
        page.set_viewport(1208, 942, 2.0);
        let pending = page.take_request().unwrap();
        assert_ne!(pending.ticket, r.ticket);
        let work = office_base(pending, 33);
        assert!(page.preflight(work.candidate).is_some());
        page.set_viewport(1240, 942, 2.0); // Translation only, but work is outstanding.
        assert!(page.take_request().is_none());
        assert!(page.preflight(work.candidate).is_none());
        assert_eq!(page.finish_idle(Ok(work)), Completion::Stale);
        let fresh = page.take_request().unwrap();
        assert_ne!(fresh.ticket, pending.ticket);
        assert_eq!(page.finish_idle(Err((fresh, "Render failed."))), Completion::Failed);
        let retry = page.retry_action().unwrap();
        page.set_viewport(1208, 1092, 2.0);
        assert_eq!(page.retry_action(), Some(retry));
        assert!(page.take_request().is_none());
        assert!(page.navigate(retry));
        assert!(page.take_request().is_some());
    }

    #[test]
    fn undispatched_resize_returns_to_the_visible_page_without_another_render() {
        for (width, height) in [(1144, 1292), (1144, 1093), (0, 0)] {
            let mut page = reader();
            let first = page.take_request().unwrap();
            let base = office_base(first, 11);
            let original = base.candidate;
            assert_eq!(page.finish_idle(Ok(base)), Completion::Installed);
            page.set_viewport(width, height, 2.0);
            assert!(!page.shown_fits(page.layout.body_size()));
            page.set_viewport(1208, 1092, 2.0); // Same fit as first; new letterbox and epoch.
            assert!(page.take_request().is_none(), "queued a render for pixels still on screen");
            assert!(matches!(page.load, Load::Ready));
            assert_displayed(&page, first, 11);
            assert!(page.generation > first.generation);
            assert!(page.preflight(original).is_none());
            assert_eq!(page.finish_idle(Ok(office_base(first, 99))), Completion::Stale);
        }
    }

    #[test]
    fn returning_to_the_same_size_does_not_cancel_page_or_palette_demand() {
        for navigate in [true, false] {
            let mut page = reader();
            let first = page.take_request().unwrap();
            assert_eq!(page.finish_idle(Ok(office_base(first, 11))), Completion::Installed);
            page.set_viewport(1144, 1292, 2.0);
            if navigate {
                assert!(page.navigate(page.pager_actions()[1]));
                assert!(page.navigate(page.pager_actions()[0]));
            } else {
                page.set_appearance(ink(true));
                page.set_appearance(None);
            }
            page.set_viewport(1144, 1092, 2.0);
            let fresh = page.take_request().expect("lost independent render demand");
            assert_eq!(fresh.page, first.page);
            assert_ne!(fresh.ticket, first.ticket);
        }
    }

    #[test]
    fn resize_round_trip_restores_only_the_installed_fit_after_its_worker_is_idle() {
        for promoted in [false, true] {
            let mut page = reader();
            let first = page.take_request().unwrap();
            assert_eq!(page.finish_idle(Ok(office_base(first, 11))), Completion::Installed);
            page.set_viewport(1144, 942, 2.0);
            let changed = page.take_request().unwrap();
            let other = office_base(changed, 22);
            assert!(page.preflight(other.candidate).is_some());
            page.set_viewport(1208, 1092, 2.0); // Same fit as A, different letterbox.
            assert!(page.preflight(other.candidate).is_none());
            assert_eq!(page.finish_idle(Err((first, "duplicate"))), Completion::Stale);
            assert!(matches!(page.load, Load::Pending(held) if held == changed));
            assert!(page.take_request().is_none());
            let late = if promoted { Ok(other) } else { Err((changed, "obsolete render")) };
            assert_eq!(page.finish_idle(late), Completion::Stale);
            assert!(matches!(page.load, Load::Ready), "returning to the installed fit left the Reader waiting");
            assert!(page.take_request().is_none() && page.retry_action().is_none());
            assert_displayed(&page, first, 11);
            assert!(!page.rasters.base_completion_current(changed.ticket));
            assert_eq!(page.finish_idle(Ok(office_base(changed, 33))), Completion::Stale);
            assert_displayed(&page, first, 11);
            #[cfg(feature = "external-pdf-zoom")]
            {
                let source = page.zoom_source().unwrap();
                assert_eq!(source.base, first.ticket);
                assert!(source.epoch > first.generation);
            }
        }
    }

    #[test]
    fn interrupted_size_request_cannot_restore_a_cancelled_or_different_fit() {
        for change in ["page", "appearance", "different fit", "hidden"] {
            let mut page = reader();
            let first = page.take_request().unwrap();
            assert_eq!(page.finish_idle(Ok(office_base(first, 11))), Completion::Installed);
            page.set_viewport(1144, 942, 2.0);
            let changed = page.take_request().unwrap();
            if change == "page" {
                assert!(page.navigate(page.pager_actions()[1]));
                assert!(page.navigate(page.pager_actions()[0]));
            } else if change == "appearance" {
                page.set_appearance(ink(true));
                page.set_appearance(None);
            }
            let height = match change { "different fit" => 993, "hidden" => 0, _ => 1092 };
            page.set_viewport(1144, height, 2.0);
            assert_eq!(page.finish_idle(Err((changed, "obsolete"))), Completion::Stale);
            assert!(if matches!(change, "hidden" | "different fit") {
                matches!(page.load, Load::Refit)
            } else { matches!(page.load, Load::Needed) });
            if change == "hidden" { assert!(page.take_request().is_none()); }
            else {
                let fresh = page.take_request().unwrap();
                assert_ne!(fresh.ticket, changed.ticket);
                assert_ne!(fresh.ticket, first.ticket);
            }
        }
    }

    #[test]
    fn shown_fit_translation_does_not_renew_adjacent_cache_authority() {
        let mut page = reader();
        let a = page.take_request().unwrap();
        assert_eq!(page.finish_idle(Ok(office_base(a, 1))), Completion::Installed);
        assert!(page.navigate(page.pager_actions()[1]));
        let b = page.take_request().unwrap();
        assert_eq!(page.finish_idle(Ok(office_base(b, 2))), Completion::Installed);
        for w in [1208, 1240, 1144] {
            page.set_viewport(w, 1092, 2.0);
            assert!(page.take_request().is_none());
            assert_displayed(&page, b, 2);
        }
        assert!(page.navigate(page.pager_actions()[0]));
        let fresh_a = page.take_request().unwrap(); // evicted on the first resize
        assert_ne!(a.ticket, fresh_a.ticket);
        assert_eq!(page.finish_idle(Ok(office_base(fresh_a, 3))), Completion::Installed);
        assert!(page.neighbor.is_none()); // b was shown, not admitted in this generation
        assert!(page.navigate(page.pager_actions()[1]));
        let fresh_b = page.take_request().unwrap();
        assert_eq!((fresh_b.page, fresh_b.body), (b.page, b.body));
        assert_ne!(fresh_b.ticket, b.ticket);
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
        assert!(page.navigate(page.pager_actions()[1]));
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
    fn resize_keeps_the_effective_pdf_source_until_a_matching_explicit_retry() {
        let mut page = reader();
        let dark = ink(true);
        page.set_appearance(dark);
        let first = install_adjacent(&mut page, 0, 7);
        page.set_viewport(720, 910, 1.0);
        let resize = page.take_request().unwrap();
        assert_eq!(resize.shown_ticket, Some(first.ticket));
        assert!(!resize.allows_appearance(None, dark));
        assert!(!resize.allows_appearance(dark, None));
        assert!(resize.allows_appearance(dark, dark) && resize.allows_appearance(None, None));
        assert_eq!(page.finish_idle(Err((resize, "Appearance changed."))), Completion::Failed);
        assert_eq!(page.visible().unwrap().image, 7);
        assert_eq!(page.rasters.base(0), Some(first.ticket));
        let retry = page.retry_action().unwrap();
        assert!(page.navigate(retry));
        assert!(!page.navigate(retry));
        let explicit = page.take_request().unwrap();
        assert_eq!(explicit.shown_ticket, Some(first.ticket));
        assert!(explicit.allows_appearance(None, dark));
        assert!(!explicit.allows_appearance(dark, None));
        assert_eq!(page.finish_idle(Ok(prepared(explicit, 8))), Completion::Installed);
        page.set_viewport(800, 860, 1.0);
        let next = page.take_request().unwrap();
        assert!(!next.allows_appearance(None, dark));
        assert_eq!(page.finish_idle(Err((next, "Appearance changed."))), Completion::Failed);
        assert!(page.navigate(page.pager_actions()[1]));
        let other = page.take_request().unwrap();
        assert!(other.allows_appearance(dark, None)); // another page's pixels are independent
        page.set_appearance(ink(false));
        assert_eq!(page.finish_idle(Err((other, "obsolete"))), Completion::Stale);
        assert!(page.navigate(page.pager_actions()[0]));
        assert!(page.take_request().unwrap().allows_appearance(dark, None)); // new palette
    }

    #[test]
    fn one_page_retries_only_on_explicit_action_with_a_fresh_ticket() {
        let mut page = reader_with_count::<u8>(1);
        let first = page.take_request().unwrap();
        assert!(!page.navigate(ActionId(0x2506))); // obsolete fixed control
        assert_eq!(page.finish_idle(Err((first, "Allocation failed."))), Completion::Failed);
        let action = page.retry_action().unwrap();
        assert!(!page.navigate(ActionId(0x2506))); // not authorized even while Failed
        assert!(!page.navigate(page.pager_actions()[0]) && !page.navigate(page.pager_actions()[1]));
        assert!(page.take_request().is_none());
        page.set_viewport(1144, 1092, 2.0);
        assert!(page.take_request().is_none());
        page.set_viewport(0, 0, 1.0);
        assert!(page.take_request().is_none());
        page.set_viewport(480, 960, 1.0);
        assert!(page.take_request().is_none());
        assert!(matches!(page.load, Load::Failed("Allocation failed.", Some(id)) if id == action));

        assert!(page.navigate(action));
        assert!(!page.navigate(action)); // Already accepted, even before dispatch.
        let retry = page.take_request().unwrap();
        assert_eq!((retry.document, retry.page), (first.document, first.page));
        assert_ne!(retry.ticket, first.ticket);
        assert_eq!(retry.body, page.layout.body_size());
        assert!(!page.navigate(action));
        assert!(page.take_request().is_none());
        assert_eq!(page.finish_idle(Err((first, "Old failure."))), Completion::Stale);
        assert_eq!(page.finish_idle(Ok(prepared(first, 1))), Completion::Stale);
        assert!(page.preflight(candidate(retry)).is_some());
        assert_eq!(page.finish_idle(Ok(prepared(retry, 2))), Completion::Installed);
        assert_eq!(page.rasters.base(0), Some(retry.ticket));
        assert_eq!(page.shown.as_ref().unwrap().image, 2);
        assert!(!page.navigate(action));
        assert!(page.take_request().is_none());
    }

    #[test]
    fn retry_owner_changes_on_refailure_return_and_new_document() {
        fn fail(page: &mut PdfPage<u8>) -> (BaseRequest, ActionId) {
            let r = page.take_request().unwrap();
            assert_eq!(page.finish_idle(Err((r, "Raster failed."))), Completion::Failed);
            (r, page.retry_action().unwrap())
        }
        let mut page = reader_with_count::<u8>(2);
        let (a, old) = fail(&mut page);
        assert!(page.navigate(old));
        let (b, current) = fail(&mut page);
        assert_eq!((a.document, a.page), (b.document, b.page));
        assert_ne!(a.ticket, b.ticket);
        assert_ne!(current, old);
        assert!(!page.navigate(old));
        assert!(page.take_request().is_none());
        assert_eq!(page.finish_idle(Err((a, "Late."))), Completion::Stale);
        assert_eq!(page.retry_action(), Some(current));
        assert!(page.navigate(current));
        assert!(!page.navigate(current));
        let (_, retired) = fail(&mut page);
        assert!(page.navigate(page.pager_actions()[1]));
        let (_, other) = fail(&mut page);
        assert!(page.navigate(page.pager_actions()[0]));
        let (back, returned) = fail(&mut page);
        assert_eq!(back.page, a.page);
        let mut replacement = reader_with_count::<u8>(1);
        let (fresh, new) = fail(&mut replacement);
        assert_ne!(fresh.document, a.document);
        for stale in [old, current, retired, other] {
            assert!(!page.navigate(stale));
            assert!(!replacement.navigate(stale));
        }
        assert!(!replacement.navigate(returned));
        assert!(replacement.take_request().is_none());
        assert!(replacement.navigate(new));
        assert!(page.navigate(returned));
    }

    #[test]
    fn pager_input_cannot_cross_pdf_visits() {
        let mut old = reader();
        let mut current = reader();
        let [old_previous, old_next] = old.pager_actions();
        let [previous, next] = current.pager_actions();
        assert!(old.navigate(old_next));
        assert!(!current.navigate(old_next));
        assert_eq!(current.target, 0);
        assert!(current.navigate(next));
        assert!(!current.navigate(old_previous));
        current.set_viewport(720, 1080, 1.0);
        assert_eq!(current.pager_actions(), [previous, next]);
        assert!(current.navigate(previous));
        assert_eq!(current.target, 0);
    }

    #[test]
    fn retry_owner_exhaustion_does_not_wrap_or_rearm() {
        let last = AtomicU32::new(PDF_ACTIONS.end - 1);
        assert_eq!(reserve_actions(&last, 2), None); // the remaining retry ID is not lost
        assert_eq!(reserve_actions(&last, 1), Some(ActionId(PDF_ACTIONS.end - 1)));
        assert_eq!(reserve_actions(&last, 1), None);
        assert_eq!(reserve_actions(&last, 1), None);
        assert_eq!(last.load(Ordering::Relaxed), PDF_ACTIONS.end);
    }

    #[test]
    fn failed_neighbor_spends_the_displayed_pages_margin_before_moving_pixels() {
        // Room for a full row below the page, part of a row, or no margin.
        for (height, case) in [(1250, 0), (1180, 1), (1050, 2)] {
            let bounds = IRect::new(0, 0, 900, height);
            let mut page = reader_with_count::<u8>(2);
            page.configure_viewport(900, height, 1.0, 1.5);
            let first = page.take_request().unwrap();
            assert_eq!(page.finish_idle(Ok(office_base(first, 11))), Completion::Installed);
            let metrics = PageMetrics::new(600, 800).unwrap();
            let before = aspect_fit(metrics, first.body).unwrap();
            let bottom = first.body.1 - ErrorSizing::new(1.0, 1.5, 2).retry_height();
            let overlap = (before.bottom - bottom).max(0);
            let expected = match case {
                0 => { assert_eq!(overlap, 0); before }
                1 => { assert!(overlap > 0 && overlap <= before.top);
                    IRect::new(before.left, before.top - overlap, before.right, bottom) }
                _ => { assert!(overlap > before.top); aspect_fit(metrics, (first.body.0, bottom)).unwrap() }
            };
            assert!(page.navigate(page.pager_actions()[1]));
            let next = page.take_request().unwrap();
            assert_eq!(page.finish_idle(Err((next, "Render failed."))), Completion::Failed);
            page.with_preview(bounds, 1.0, 1.5, |rect, image| {
                assert_eq!(*image, 11);
                assert_eq!(rect, expected, "move only the overlap with Retry");
                ui!(frame(rect, None) {})
            }, |root| {
                let Content::Frame { children: [_, title, _, body, _, _] } = root.content else { panic!() };
                assert!(matches!(title.content, Content::Text { text: "PDF · Page 1 of 2" }));
                let Content::Frame { children: [image, retry] } = body.content else { panic!() };
                assert_eq!(image.bounds, expected);
                assert_eq!(retry.bounds.top, bottom);
                assert!(image.bounds.bottom <= retry.bounds.top);
            });
        }
    }

    #[test]
    fn roomy_error_keeps_the_stock_slots_when_retry_needs_a_taller_row() {
        for (density, font) in [(1.0, 1.5), (1.3, 1.0)] {
            let bounds = IRect::new(0, 0, 900, 1050);
            let mut page = reader_with_count::<u8>(2);
            page.configure_viewport(bounds.right, bounds.bottom, density, font);
            let request = page.take_request().unwrap();
            assert_eq!(page.finish_idle(Err((request, "Render failed."))), Completion::Failed);
            page.with_preview(bounds, density, font, |_, _| panic!("no page was rendered"), |root| {
                let Content::Frame { children: [back, title, notice, body, _, next] } = root.content
                    else { panic!("a full-sized Retry fits the normal Reader layout"); };
                assert!(matches!(back.content, Content::Button { label: "Back", .. }));
                assert!(matches!(title.content, Content::Text { text: "PDF" }));
                assert_eq!(body.bounds, page.layout.body_bounds());
                assert!(matches!(next.content, Content::Button { label: "Next", enabled: true, .. }));
                let Content::Frame { children: [slot] } = body.content else { panic!("Retry slot"); };
                let Content::PassThroughFrame { children: [button] } = slot.content else { panic!("Retry target"); };
                assert!(matches!(button.content, Content::Button { label: "Retry page 1", enabled: true, action, .. }
                    if Some(action) == page.retry_action()));
                assert!(ErrorSizing::new(density, font, 1).fits_retry(slot.bounds));
                assert_eq!(slot.bounds.bottom, body.bounds.bottom - body.bounds.top);
                #[cfg(feature = "managed-document-editor")]
                assert!(matches!(notice.content, Content::AndroidPoliteStatus { text: "Could not load page 1: Render failed." }));
                assert!(notice.bounds.bottom <= body.bounds.top);
            });
        }
    }

    #[test]
    fn failed_page_exposes_stock_retry_reason_and_both_navigation_actions() {
        use native_ui::dsl::Content;
        fn visible(node: &Node<'_>, label: &str, action: Option<ActionId>) -> bool {
            match node.content {
                Content::Button { label: name, action: id, enabled: true, .. } =>
                    action == Some(id) && name == label && node.bounds.right > node.bounds.left
                        && node.bounds.bottom > node.bounds.top,
                #[cfg(feature = "managed-document-editor")]
                Content::AndroidPoliteStatus { text } => action.is_none() && text == label,
                Content::Text { text } => action.is_none() && text == label,
                Content::Frame { children } => children.iter().any(|child| visible(child, label, action)),
                _ => false,
            }
        }
        let mut page = reader_with_count::<AndroidBitmap>(3);
        let back = page.home;
        assert!(page.navigate(page.pager_actions()[1]));
        let r = page.take_request().unwrap();
        fn retry_button(node: &Node<'_>) -> Option<ActionId> {
            match node.content {
                Content::Button { label: "Retry page 2", action, enabled: true, .. }
                    if node.bounds.right > node.bounds.left && node.bounds.bottom > node.bounds.top => Some(action),
                Content::Frame { children } | Content::PassThroughFrame { children } => children.iter().find_map(retry_button),
                _ => None,
            }
        }
        assert_eq!(page.with_node(IRect::new(0, 0, 1144, 1092), 2.0, 1.0, retry_button), None);
        assert_eq!(page.finish_idle(Err((r, "Render failed."))), Completion::Failed);
        let action = page.with_node(IRect::new(0, 0, 1144, 1092), 2.0, 1.0, retry_button).unwrap();
        page.with_node(IRect::new(0, 0, 1144, 1092), 2.0, 1.0, |node| {
            assert_eq!(retry_button(node), Some(action));
            assert!(visible(node, "Could not load page 2: Render failed.", None));
            assert!(visible(node, "PDF", None));
            assert!(!visible(node, "PDF · Page 2 of 3", None));
            for (label, id) in [("Back", back), ("Previous", page.pager_actions()[0]), ("Next", page.pager_actions()[1])] {
                assert!(visible(node, label, Some(id)));
            }
        });
        assert!(page.navigate(action));
        assert_eq!(page.with_node(IRect::new(0, 0, 1144, 1092), 2.0, 1.0, retry_button), None);
    }

    #[test]
    fn failed_fit_replacement_keeps_the_page_projection_and_owns_only_its_corner() {
        let mut page = reader();
        let first = page.take_request().unwrap();
        assert_eq!(page.finish_idle(Ok(office_base(first, 11))), Completion::Installed);
        page.set_viewport(1144, 942, 2.0);
        let failed = page.take_request().unwrap();
        let fit = aspect_fit(PageMetrics::new(600, 800).unwrap(), failed.body).unwrap();
        let check = |page: &PdfPage<u8>, retry: Option<ActionId>| {
            page.with_preview(IRect::new(0, 0, 1144, 942), 2.0, 1.0, |rect, image| {
                assert_eq!(*image, 11);
                assert_eq!(rect, fit, "Retry must not rescale the displayed page");
                ui!(frame(rect, None) {})
            }, |root| {
                let Content::Frame { children: [_, _, _, body, _, _] } = root.content else { panic!("stock reader"); };
                let Content::Frame { children: [image, slot] } = body.content else { panic!("stable image and retry slots"); };
                assert_eq!(image.bounds, fit);
                let Content::PassThroughFrame { children: [button] } = slot.content else { panic!("retry slot"); };
                if let Some(id) = retry {
                    assert_eq!(slot.bounds, IRect::new(fit.right-16-208, fit.top+16, fit.right-16, fit.top+16+96));
                    assert_eq!(button.bounds, IRect::new(0, 0, 208, 96));
                    assert!(matches!(button.content, Content::Button { label: "Retry page 1", action, enabled: true, .. } if action == id));
                } else {
                    assert_eq!(slot.bounds, IRect::new(0, 0, 0, 0));
                    assert!(matches!(button.content, Content::Button { enabled: false, .. }));
                }
            });
        };
        assert_eq!(page.finish_idle(Err((failed, "Render failed."))), Completion::Failed);
        let retry = page.retry_action().unwrap();
        check(&page, Some(retry));
        assert!(page.navigate(retry));
        check(&page, None);
        assert!(!page.navigate(retry));
    }

    fn visible_notice<'a>(slot: &Node<'a>) -> Option<(IRect, &'a str)> {
        let Content::PassThroughFrame { children: [node] } = slot.content else { return None };
        #[cfg(feature = "managed-document-editor")]
        let Content::AndroidPoliteStatus { text } = node.content else { return None };
        #[cfg(not(feature = "managed-document-editor"))]
        let Content::Text { text } = node.content else { return None };
        let r = slot.bounds;
        assert_eq!(node.bounds, IRect::new(0, 0, r.right - r.left, r.bottom - r.top));
        if r.right > r.left && r.bottom > r.top { Some((r, text)) }
        else { assert!(text.is_empty()); None }
    }

    // Read a visible action in root coordinates, including a retained pager slot.
    fn compact_button(children: &[Node<'_>], name: &str) -> Option<(IRect, ActionId, bool)> {
        children.iter().find_map(|n| {
            let r = n.bounds;
            if r.left >= r.right || r.top >= r.bottom { return None; }
            let leaf = match &n.content {
                Content::PassThroughFrame { children: [child] } => {
                    assert_eq!(child.bounds, IRect::new(0, 0, r.right - r.left, r.bottom - r.top));
                    child
                }
                _ => n,
            };
            if leaf.content.button_caption()? != name { return None; }
            let (id, enabled) = leaf.content.button_action()?;
            Some((r, id, enabled))
        })
    }

    #[cfg(feature = "managed-document-editor")]
    #[test]
    fn compact_error_exposes_reason_once_without_changing_actions() {
        const STATUS: &str = "Could not load page 1: Invalid PDF page.";
        let mut page = reader();
        let request = page.take_request().unwrap();
        assert_eq!(page.finish_idle(Err((request, "Invalid PDF page."))), Completion::Failed);
        let retry = page.retry_action().unwrap();
        for (w, h, notice, detail_owner) in [
            (160, 336, Some(STATUS), None),
            (176, 80, Some("PDF error"), Some("Retry page 1")),
            (176, 48, None, Some("Retry page 1")),
            (64, 48, None, Some("Back")),
            (160, 336, Some(STATUS), None),
        ] {
            page.set_viewport(w, h, 1.0);
            page.with_preview(IRect::new(0, 0, w, h), 1.0, 1.0, |_, _| panic!("no bitmap"), |root| {
                let Content::Frame { children } = root.content else { panic!("compact error panel") };
                let Content::PassThroughFrame { children: [label] } = children[1].content
                    else { panic!("retained notice slot") };
                assert!(matches!(label.content, Content::AndroidPoliteStatus { text } if text == notice.unwrap_or("")),
                    "the notice must remain a polite status even when its slot is hidden");
                assert_eq!(children.iter().find_map(visible_notice).map(|(_, text)| text), notice);
                let mut captions = Vec::new();
                let Content::PassThroughFrame { children: [again] } = children[2].content
                    else { panic!("Retry slot must not disappear while Back is still visible"); };
                let retry_visible = w != 64;
                if !retry_visible {
                    assert_eq!(children[2].bounds, IRect::new(0, 0, 0, 0));
                    assert_eq!(again.content.button_action(), Some((retry, false)));
                    assert_eq!(again.content.button_name(), Some("Retry page 1"));
                }
                for node in [Some(&children[0]), retry_visible.then_some(again)].into_iter().flatten() {
                    if let Some(caption) = node.content.button_caption() {
                        assert_eq!(node.content.button_action(), Some((if caption == "Back" { page.home } else { retry }, true)));
                        if Some(caption) == detail_owner {
                            assert_eq!(node.content.button_name().unwrap(), format!("{caption}. {STATUS}"));
                        } else { assert_eq!(node.content.button_name(), Some(caption)); }
                        captions.push(caption);
                    }
                }
                assert_eq!(captions, if w == 64 { &["Back"][..] } else { &["Back", "Retry page 1"][..] });
            });
        }
    }

    #[test]
    fn compact_refit_failure_keeps_the_admitted_bitmap_between_recovery_controls() {
        let mut page = reader();
        let first = page.take_request().unwrap();
        assert_eq!(page.finish_idle(Ok(office_base(first, 11))), Completion::Installed);
        page.set_viewport(360, 320, 1.0);
        let failed = page.take_request().unwrap();
        assert_eq!(page.finish_idle(Err((failed, "Render failed."))), Completion::Failed);
        let retry = page.retry_action().unwrap();
        let bounds = IRect::new(0, 0, 360, 320);
        page.with_preview(bounds, 1.0, 1.0, |rect, image| {
            assert_eq!(*image, 11);
            ui!(frame(rect, None) {})
        }, |root| {
            let Content::Frame { children } = root.content else { panic!("compact reader"); };
            let (back, _, _) = compact_button(children, "Back").unwrap();
            let (recovery, id, enabled) = compact_button(children, "Retry page 1").unwrap();
            assert!(enabled && id == retry);
            let (previous, _, prev_enabled) = compact_button(children, "Previous").unwrap();
            let (next, _, next_enabled) = compact_button(children, "Next").unwrap();
            assert!(!prev_enabled && next_enabled);
            let (notice, label) = children.iter().find_map(visible_notice).unwrap();
            let top = back.bottom.max(notice.bottom).max(recovery.bottom);
            let end = previous.top.min(next.top);
            let size = aspect_fit(PageMetrics::new(600, 800).unwrap(), (360, end - top)).unwrap();
            let expected = IRect::new(size.left, top + size.top, size.right, top + size.bottom);
            assert!(children.iter().any(|n| matches!(n.content, Content::Frame { .. }) && n.bounds == expected),
                "compact recovery dropped the already displayed page");
            assert_eq!(label, "Page 1: Detail unavailable. Render failed.");
        });
        // With no remaining vertical space the actions take precedence.
        page.set_viewport(176, 48, 1.0);
        page.with_preview(IRect::new(0, 0, 176, 48), 1.0, 1.0, |_, _| panic!("no image space"), |root| {
            let Content::Frame { children } = root.content else { panic!("compact reader"); };
            assert_eq!(compact_button(children, "Back").map(|(_, id, on)| (id, on)), Some((page.home, true)));
            assert_eq!(compact_button(children, "Retry page 1").map(|(_, id, on)| (id, on)), Some((retry, true)));
        });
        assert!(page.take_request().is_none());
        assert!(page.navigate(retry));
        assert!(!page.navigate(retry));
    }

    #[test]
    fn compact_landscape_fit_uses_its_actual_body_for_demand_and_display() {
        for (w, h, density, font) in [(640,160,1.0,1.0),(1280,320,2.0,1.0),(1080,192,1.0,2.0)] {
            let mut page = reader();
            page.configure_viewport(w, h, density, font);
            let r = page.take_request().unwrap();
            let plan = candidate(r).plan;
            assert_eq!(r.body, page.layout.body_size());
            assert!(r.body.1 >= (88.0 * density) as i32);
            assert_eq!(page.finish_idle(Ok(prepared(r, 9))), Completion::Installed);
            let bounds = IRect::new(0, 0, w, h);
            let body = page.layout.body_bounds();
            page.with_preview(bounds, density, font, |rect, image| {
                assert_eq!(*image, 9);
                assert_eq!(rect, aspect_fit(portrait(), r.body).unwrap());
                assert!((rect.bottom - rect.top) as u32 - plan.size.height() <= 2);
                ui!(text(rect, None, "page"))
            }, |node| {
                let Content::Frame { children } = node.content else { panic!("PDF frame") };
                let [back, scope, status, surface, previous, next] = children else { panic!("PDF controls") };
                assert_eq!(surface.bounds, body);
                for n in [back, scope, status, previous, next] {
                    assert!(n.bounds.bottom <= body.top && n.bounds.right > n.bounds.left);
                }
                assert!(matches!(next.content, Content::Button { label: "Next", enabled: true, .. }));
                assert!(matches!(previous.content, Content::Button { label: "Previous", enabled: false, .. }));
            });
        }
    }

    #[test]
    fn compact_pdf_font_change_retires_only_a_different_fit() {
        let mut page = reader();
        page.configure_viewport(1080, 192, 1.0, 1.0);
        let old = page.take_request().unwrap();
        assert!(page.configure_viewport(1080, 192, 1.0, 2.0));
        assert!(page.take_request().is_none());
        assert_eq!(page.finish_idle(Ok(prepared(old, 1))), Completion::Stale);
        let current = page.take_request().unwrap();
        assert_ne!(old.body, current.body);
        assert_eq!(page.finish_idle(Ok(prepared(current, 2))), Completion::Installed);
        assert!(!page.configure_viewport(1080, 192, 1.0, 2.0));
        assert!(page.take_request().is_none());
        for (w, h, density, font) in [(360,320,1.0,2.0), (640,160,1.0,2.0), (1144,1092,2.0,1.0), (0,0,1.0,1.0)] {
            page.configure_viewport(w, h, density, font);
            assert_eq!(page.layout.body_bounds(), ReaderLayout::new(w, h, density).body_bounds());
        }
    }

    #[test]
    fn narrow_failed_pdf_pages_keep_every_available_direction() {
        let reason = "Could not render the PDF page.";
        let width = 160;
        for (failed_page, go_forward, height) in [(0, true, 272), (2, false, 272), (1, false, 336), (1, true, 336)] {
            let mut page = reader();
            page.set_viewport(width, height, 1.0);
            for n in 0..failed_page {
                install_adjacent(&mut page, n, n as u8);
                assert!(page.navigate(page.pager_actions()[1]));
            }
            let request = page.take_request().unwrap();
            assert_eq!(request.page, failed_page);
            assert_eq!(page.finish_idle(Err((request, reason))), Completion::Failed);
            let retry = page.retry_action().unwrap();
            let number = failed_page + 1;
            let bounds = IRect::new(0, 0, width, height);
            let size = ErrorSizing::new(1.0, 1.0, number);
            let handle = page.with_preview(bounds, 1.0, 1.0, |_, _| panic!("another page's pixels"), |root| {
                let Content::Frame { children } = root.content else { panic!("expected recovery controls") };
                let button = |name: &str| compact_button(children, name)
                    .and_then(|(r, id, enabled)| enabled.then_some((r, id)));
                let (back_bounds, back) = button("Back").unwrap();
                assert_eq!(back, page.home);
                assert!(size.fits_back(back_bounds));
                let (retry_bounds, retry_id) = button(&format!("Retry page {number}")).unwrap();
                assert_eq!(retry_id, retry);
                assert!(size.fits_retry(retry_bounds));
                let message = format!("Could not load page {number}: {reason}");
                assert!(children.iter().find_map(visible_notice).is_some_and(|(r, text)| text == message && size.fits_text(r, text)));
                let pager = [button("Previous"), button("Next")];
                assert_eq!(pager.map(|b| b.map(|(_, a)| a)), [
                    (failed_page > 0).then_some(page.pager_actions()[0]),
                    (failed_page < 2).then_some(page.pager_actions()[1]),
                ], "available page navigation at {width}x{height} after page {number} failed");
                for (r, _) in pager.into_iter().flatten() { assert!(size.fits_action(r)); }
                for (i, node) in children.iter().enumerate() {
                    let a = node.bounds;
                    assert!(a.left >= 0 && a.right <= width && a.top >= 0 && a.bottom <= height);
                    for b in &children[..i] {
                        let b = b.bounds;
                        assert!(a.left >= b.right || a.right <= b.left || a.top >= b.bottom || a.bottom <= b.top);
                    }
                }
                pager[usize::from(go_forward)].unwrap().1
            });
            assert!(page.take_request().is_none(), "drawing the error must not retry it");
            assert!(page.navigate(handle));
            assert!(!page.navigate(retry), "Retry belongs to the old page");
            if go_forward {
                assert_eq!(page.take_request().unwrap().page, failed_page + 1);
            } else {
                assert!(page.take_request().is_none(), "return to the retained page");
                assert_eq!(page.shown_page(), Some(failed_page - 1));
            }
        }
    }

    #[test]
    fn compact_error_pager_can_leave_a_failed_middle_page_in_either_direction() {
        for (w, h, font) in [(640, 160, 1.0), (360, 320, 2.0)] {
            for forward in [false, true] {
                let mut page = reader();
                page.set_viewport(w, h, 1.0);
                install_adjacent(&mut page, 0, 7);
                assert!(page.navigate(page.pager_actions()[1]));
                let failed = page.take_request().unwrap();
                assert_eq!(page.finish_idle(Err((failed, "Render failed."))), Completion::Failed);
                let retry = page.retry_action().unwrap();
                let action = page.with_preview(IRect::new(0, 0, w, h), 1.0, font,
                    |_, _| panic!("must not show a different page"), |root| {
                        let Content::Frame { children } = root.content else { panic!("compact frame"); };
                        let action = |name| compact_button(children, name)
                            .and_then(|(_, id, enabled)| enabled.then_some(id));
                        assert_eq!(action("Back"), Some(page.home));
                        assert_eq!(action("Retry page 2"), Some(retry));
                        assert_eq!([action("Previous"), action("Next")], page.pager_actions().map(Some),
                            "navigation fits without dropping the error or Retry");
                        assert!(children.iter().find_map(visible_notice).is_some_and(|(_, text)| text == "Could not load page 2: Render failed."));
                        action(if forward { "Next" } else { "Previous" }).unwrap()
                    });
                assert!(page.navigate(action));
                assert!(!page.navigate(retry));
                let next = page.take_request();
                if forward { assert_eq!(next.unwrap().page, 2); }
                else { assert!(next.is_none()); assert_eq!(page.shown_page(), Some(0)); }
            }
        }
    }

    #[test]
    fn compact_error_resize_rebinds_pager_slots_without_replacing_retry() {
        let mut page = reader();
        page.set_viewport(160, 336, 1.0);
        let failed = page.take_request().unwrap();
        assert_eq!(page.finish_idle(Err((failed, "Could not render the PDF page."))), Completion::Failed);
        let retry = page.retry_action().unwrap();
        for (w, h, message) in [
            (160, 336, Some("Could not load page 1: Could not render the PDF page.")),
            (160, 224, Some("Could not load page 1: Could not render the PDF page.")),
            (176, 80, Some("PDF error")), (176, 48, None),
            (160, 336, Some("Could not load page 1: Could not render the PDF page.")),
        ] {
            page.set_viewport(w, h, 1.0);
            page.with_preview(IRect::new(0, 0, w, h), 1.0, 1.0, |_, _| panic!("no bitmap"), |root| {
                let Content::Frame { children: [back, notice, again, prev, next] } = root.content
                    else { panic!("Back, notice and Retry must keep their native child positions"); };
                assert_eq!(compact_button(std::slice::from_ref(back), "Back"), Some((back.bounds, page.home, true)));
                assert_eq!(visible_notice(notice).map(|(_, text)| text), message);
                if message.is_none() { assert_eq!(notice.bounds, IRect::new(0, 0, 0, 0)); }
                assert_eq!(compact_button(std::slice::from_ref(again), "Retry page 1"), Some((again.bounds, retry, true)));
                for (slot, available, name, id) in [(prev, false, "Previous", page.pager_actions()[0]),
                    (next, h == 336, "Next", page.pager_actions()[1])] {
                    let Content::PassThroughFrame { children: [b] } = slot.content else { panic!("stable pager slot"); };
                    let Content::Button { label, action, enabled, .. } = b.content else { panic!("pager button"); };
                    assert_eq!((label, enabled), (name, available));
                    assert_eq!(action, if available { id } else { ActionId(0) });
                    if available {
                        assert!(ErrorSizing::new(1.0, 1.0, 1).fits_action(slot.bounds));
                    } else {
                        assert_eq!(slot.bounds, IRect::new(0, 0, 0, 0));
                        assert_eq!(b.bounds, slot.bounds);
                    }
                }
            });
            assert!(page.take_request().is_none());
        }
        assert!(page.navigate(retry));
        assert_eq!(page.take_request().unwrap().page, 0);
    }

    #[test]
    fn compact_error_pager_does_not_reserve_disabled_controls_for_a_single_page() {
        let mut page = reader_with_count::<u8>(1);
        page.set_viewport(360, 320, 1.0);
        let failed = page.take_request().unwrap();
        assert_eq!(page.finish_idle(Err((failed, "Render failed."))), Completion::Failed);
        page.with_preview(IRect::new(0, 0, 360, 320), 1.0, 1.0, |_, _| panic!("no bitmap"), |root| {
            let Content::Frame { children } = root.content else { panic!("compact frame"); };
            assert!(compact_button(children, "Retry page 1").is_some_and(|(_, _, enabled)| enabled));
            assert_eq!(children.len(), 3, "single-page error has no pager slots");
        });
    }

    #[test]
    fn failed_preview_names_the_actual_old_page_only_when_submitted() {
        fn has_text(root: &Node<'_>, label: &str) -> bool {
            match root.content {
                Content::Text { text } => text == label,
                #[cfg(feature = "managed-document-editor")]
                Content::AndroidPoliteStatus { text } => text == label,
                Content::Frame { children } | Content::PassThroughFrame { children } => children.iter().any(|n| has_text(n, label)),
                _ => false,
            }
        }
        fn retry_button(root: &Node<'_>) -> Option<ActionId> {
            if root.content.button_caption() == Some("Retry page 2") {
                return root.content.button_action().and_then(|(id, enabled)| enabled.then_some(id));
            }
            match root.content {
                Content::Frame { children } | Content::PassThroughFrame { children } => children.iter().find_map(retry_button),
                _ => None,
            }
        }
        for (width, height, density, old_page_visible) in [
            (1144, 1092, 2.0, true), (640, 160, 1.0, false),
            (360, 320, 1.0, false), (720, 216, 2.0, false),
        ] {
            let mut page = reader();
            page.set_viewport(width, height, density);
            let shown = install_adjacent(&mut page, 0, 11);
            assert!(page.navigate(page.pager_actions()[1]));
            let failed = page.take_request().unwrap();
            assert_eq!(page.finish_idle(Err((failed, "Render failed."))), Completion::Failed);
            let failed_action = page.retry_action().unwrap();
            let mut painted = false;
            page.with_preview(IRect::new(0, 0, width, height), density, 1.0, |fit, image| {
                assert_eq!(*image, 11);
                assert_eq!(fit, aspect_fit(portrait(), (shown.body.0, shown.body.1 - 96)).unwrap());
                painted = true; // Generic image factory only, not a native pixel claim.
                ui!(frame(fit, None) {})
            }, |root| {
                assert_eq!(retry_button(root), Some(failed_action));
                assert!(has_text(root, "Could not load page 2: Render failed."));
                assert_eq!(has_text(root, "PDF · Page 1 of 3"), old_page_visible);
                assert!(!has_text(root, "PDF · Page 2 of 3"));
            });
            assert_eq!(painted, old_page_visible);
            assert_displayed(&page, shown, 11);
            assert_eq!(page.generation, shown.generation);
            assert!(page.take_request().is_none());
            assert!(page.navigate(failed_action));
            let retry = page.take_request().unwrap();
            assert_eq!((retry.page, retry.body, retry.generation), (failed.page, failed.body, failed.generation));
            assert_ne!(retry.ticket, failed.ticket);
        }

        // A failed resize replacement of the same page is not an old-page claim.
        let mut page = reader();
        let shown = install_adjacent(&mut page, 0, 11);
        page.set_viewport(1144, 942, 2.0);
        let failed = page.take_request().unwrap();
        assert_eq!(failed.page, shown.page);
        assert_eq!(page.finish_idle(Err((failed, "Render failed."))), Completion::Failed);
        page.with_preview(IRect::new(0, 0, 1144, 942), 2.0, 1.0,
            |fit, image| { assert_eq!(*image, 11); ui!(frame(fit, None) {}) },
            |root| {
                assert!(has_text(root, "PDF"));
                assert!(!has_text(root, "PDF · Page 1 of 3"));
                assert!(has_text(root, "Page 1: Detail unavailable. Render failed."));
            });
        assert_displayed(&page, shown, 11);
    }

    #[test]
    fn hidden_body_waits_for_idle_and_failed_navigation_keeps_the_last_shown_page() {
        let mut page = reader();
        let first = page.take_request().unwrap();
        assert_eq!(page.finish_idle(Ok(prepared(first, 1))), Completion::Installed);
        assert!(page.navigate(page.pager_actions()[1]));
        let obsolete = page.take_request().unwrap();
        assert!(page.navigate(page.pager_actions()[1])); // The newest target survives the outstanding call.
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
        let action = page.retry_action().unwrap();
        assert!(page.navigate(action));
        let retry = page.take_request().unwrap();
        assert_eq!(retry.page, current.page);
        assert_ne!(retry.ticket, current.ticket);
        assert_eq!(page.finish_idle(Ok(prepared(current, 9))), Completion::Stale);
        assert_eq!(page.shown.as_ref().unwrap().image, 1);
        assert_eq!(page.finish_idle(Err((retry, "Still unavailable."))), Completion::Failed);
        assert!(page.navigate(page.pager_actions()[0]));
        assert_eq!(page.take_request().unwrap().page, 1);
    }

    fn install_adjacent(page: &mut PdfPage<u8>, index: u32, image: u8) -> BaseRequest {
        let r = page.take_request().expect("one Work::Render");
        assert_eq!(r.page, index);
        assert!(page.preflight(candidate(r)).is_some());
        assert_eq!(page.finish_idle(Ok(prepared(r, image))), Completion::Installed);
        r
    }

    fn assert_displayed(page: &PdfPage<u8>, r: BaseRequest, image: u8) {
        let base = page.shown.as_ref().unwrap();
        assert_eq!((base.candidate.request(), base.image), (r, image));
        assert_eq!(page.shown_page(), Some(r.page)); // Source of the UI scope caption.
        assert_eq!(page.rasters.base(r.page), Some(r.ticket));
    }

    #[test]
    fn adjacent_round_trip_dispatches_only_the_first_two_renders() {
        let mut page = reader();
        let one = install_adjacent(&mut page, 0, 31);
        assert!(page.navigate(page.pager_actions()[1]));
        assert_displayed(&page, one, 31);
        let two = install_adjacent(&mut page, 1, 92);
        for (action, original, image) in [(page.pager_actions()[0], one, 31), (page.pager_actions()[1], two, 92)] {
            assert!(page.navigate(action));
            assert!(page.take_request().is_none());
            assert_displayed(&page, original, image);
        }
    }

    #[test]
    fn render_miss_names_the_displayed_source_after_neighbor_cache_swaps() {
        let mut page = reader();
        let first = install_adjacent(&mut page, 0, 31);
        assert_eq!(first.shown_ticket, None);
        assert!(page.navigate(page.pager_actions()[1]));
        let second = install_adjacent(&mut page, 1, 92);
        assert_eq!(second.shown_ticket, Some(first.ticket));
        assert!(page.navigate(page.pager_actions()[0]));
        assert!(page.take_request().is_none());
        assert_eq!(page.shown_ticket(), Some(first.ticket));
        assert!(page.navigate(page.pager_actions()[1]));
        assert!(page.take_request().is_none());
        assert_eq!(page.shown_ticket(), Some(second.ticket));
        assert!(page.navigate(page.pager_actions()[1]));
        let third = page.take_request().unwrap();
        assert_eq!(third.page, 2);
        assert_eq!(third.shown_ticket, Some(second.ticket));
        assert!(page.neighbor.is_none());
        assert_displayed(&page, second, 92);
        assert!(page.navigate(page.pager_actions()[0]));
        assert_eq!(page.finish_idle(Ok(prepared(third, 99))), Completion::Stale);
        assert!(page.take_request().is_none());
        assert_displayed(&page, second, 92);
    }

    #[test]
    fn adjacent_ticket_misses_after_resize_even_when_original_geometry_returns() {
        for resize_back in [false, true] {
            let mut page = reader();
            let old = install_adjacent(&mut page, 0, 11);
            assert!(page.navigate(page.pager_actions()[1]));
            install_adjacent(&mut page, 1, 22);
            page.set_viewport(1144, 942, 2.0);
            if resize_back { page.set_viewport(1144, 1092, 2.0); }
            assert!(page.navigate(page.pager_actions()[0]));
            let new = install_adjacent(&mut page, 0, 33);
            assert_eq!(new.body == old.body, resize_back);
            assert_ne!(new.ticket, old.ticket);
            assert_displayed(&page, new, 33);
        }
    }

    #[test]
    fn stale_adjacent_ack_neither_swaps_pixels_nor_releases_pending_render() {
        let mut page = reader();
        let one = install_adjacent(&mut page, 0, 11);
        assert!(page.navigate(page.pager_actions()[1]));
        let two = install_adjacent(&mut page, 1, 22);
        assert!(page.navigate(page.pager_actions()[1]));
        let three = page.take_request().unwrap();
        assert_eq!(three.page, 2);
        assert!(page.preflight(candidate(three)).is_some());
        // Miss for page three evicted the neighbor, not the visible page two.
        assert!(page.navigate(page.pager_actions()[0]));
        assert!(page.take_request().is_none());
        assert_eq!(page.finish_idle(Ok(prepared(three, 99))), Completion::Stale);
        assert!(page.take_request().is_none());
        assert_displayed(&page, two, 22);
        assert_eq!(page.rasters.base(one.page), None);
        assert!(page.navigate(page.pager_actions()[1]));
        let current = page.take_request().unwrap();
        assert_eq!(current.page, three.page);
        assert_ne!(current.ticket, three.ticket);
        assert_eq!(page.finish_idle(Ok(prepared(three, 99))), Completion::Stale);
        assert_eq!(page.finish_idle(Err((three, "duplicate"))), Completion::Stale);
        assert_displayed(&page, two, 22);
        assert!(page.take_request().is_none());
        assert!(page.preflight(candidate(current)).is_some());
        assert_eq!(page.finish_idle(Ok(prepared(current, 33))), Completion::Installed);
        assert_displayed(&page, current, 33);
    }

    #[test]
    fn reopened_reader_never_inherits_either_adjacent_ticket() {
        let mut old = reader();
        let one = install_adjacent(&mut old, 0, 11);
        assert!(old.navigate(old.pager_actions()[1]));
        let two = install_adjacent(&mut old, 1, 22);
        let document = reader().document;
        assert_ne!(document, one.document);
        let scope = RenderScope { document: 4, lease: 2, generation: 3 };
        let mut fresh = PdfPage::new(document, scope, 3).unwrap();
        fresh.set_viewport(1144, 1092, 2.0);
        assert_eq!(fresh.shown_page(), None);
        for prior in [one, two] {
            let r = fresh.take_request().expect("fresh document must render");
            assert_eq!((r.document, r.page), (document, prior.page));
            assert_ne!(r.ticket, prior.ticket);
            assert!(fresh.preflight(candidate(prior)).is_none());
            assert_eq!(fresh.finish_idle(Ok(prepared(prior, 99))), Completion::Stale);
            assert_eq!(fresh.finish_idle(Ok(prepared(r, 44))), Completion::Installed);
            assert_displayed(&fresh, r, 44);
            if prior == one { assert!(fresh.navigate(fresh.pager_actions()[1])); }
        }
    }

    #[test]
    fn backing_out_of_transient_failure_keeps_original_pixels_and_ticket() {
        let mut page = reader();
        let one = install_adjacent(&mut page, 0, 61);
        assert!(page.navigate(page.pager_actions()[1]));
        let failed = page.take_request().unwrap();
        assert_eq!(failed.page, 1);
        assert_eq!(page.finish_idle(Err((failed, "transient"))), Completion::Failed);
        assert_displayed(&page, one, 61);
        assert!(page.navigate(page.pager_actions()[0]));
        assert!(page.take_request().is_none());
        assert_displayed(&page, one, 61);
        assert!(page.navigate(page.pager_actions()[1]));
        let retry = install_adjacent(&mut page, 1, 62);
        assert_ne!(retry.ticket, failed.ticket);
    }

    #[test]
    fn replacement_charges_the_shown_receipt_until_install_even_at_the_live_limit() {
        let mut page = reader();
        let first = page.take_request().unwrap();
        assert_eq!(first.shown_bytes, 0);
        let limit = RasterSize::MAX_RETAINED_ARGB_BYTES as u32;
        let mut old = prepared(first, 7);
        old.candidate = old.candidate.plan.charge(limit).unwrap();
        assert_eq!(page.finish_idle(Ok(old)), Completion::Installed);
        assert!(page.navigate(page.pager_actions()[1]));
        let next = page.take_request().unwrap();
        assert_eq!(next.shown_bytes, limit);
        assert!(next.fits_live(limit));
        assert!(!next.fits_live(limit + 4));
        assert!(!next.fits_live(u32::MAX));
        let mut new = prepared(next, 8);
        assert!(new.candidate.plan.charge(limit + 4).is_none());
        new.candidate = new.candidate.plan.charge(limit).unwrap();
        assert!(page.preflight(new.candidate).is_some());
        assert_displayed(&page, first, 7);
        assert_eq!(page.finish_idle(Ok(new)), Completion::Installed);
        assert_displayed(&page, next, 8);
        assert!(page.neighbor.is_none());
    }

    #[test]
    fn actual_allocation_charge_limits_idle_pair_and_reserves_worker_on_miss() {
        // Same nominal pages. Real allocation bytes, including padding, decide the tie.
        let half = (RasterSize::MAX_RETAINED_ARGB_BYTES / 2) as u32;
        for extra in [0, 4] {
            let mut page = reader();
            let install = |page: &mut PdfPage<u8>, bytes, image| {
                let r = page.take_request().unwrap();
                let mut base = prepared(r, image);
                base.candidate = base.candidate.plan.charge(bytes).unwrap();
                assert_eq!(page.finish_idle(Ok(base)), Completion::Installed);
                r
            };
            let a = install(&mut page, half, 1);
            assert!(page.navigate(page.pager_actions()[1]));
            let b = install(&mut page, half + extra, 2);
            assert_eq!(page.neighbor.is_some(), extra == 0);
            assert_eq!(page.rasters.base(a.page).is_some(), extra == 0);
            assert_displayed(&page, b, 2);
            assert!(page.navigate(page.pager_actions()[1]));
            let pending = page.take_request().unwrap();
            assert!(page.neighbor.is_none());
            assert_eq!(pending.shown_bytes, half + extra);
            assert_eq!(page.rasters.base(a.page), None);
            assert_displayed(&page, b, 2);
            assert_eq!(page.finish_idle(Err((pending, "allocation failed"))), Completion::Failed);
            assert_displayed(&page, b, 2);
        }
    }
}
