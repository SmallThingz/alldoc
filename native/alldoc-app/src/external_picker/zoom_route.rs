//! UI-side single-slot regional raster protocol. A successful blank presentation
//! wakes the reducer; presenting or repeatedly measuring a tree never submits work.
use super::{
    PdfPage, Work, pdf_page::ReflowBase,
    pdf_zoom::{fit_entry, with_stable_fit_zoom_node, ZoomActions, ZoomControl, ZoomLayout, ZoomPose,
        ZoomAnchor, ZoomSource, ZoomStage, ZoomUpdate},
    zoom_mount::Gate,
    zoom_worker::{ZoomCandidate, ZoomImage, ZoomRenderFailure, ZoomReply, ZoomRequest, ZoomWork},
};
use native_ui::{android::ServiceWake, dsl::{ActionId, Content, Node}, ui, IRect};
use std::{cell::Cell, sync::{Arc, atomic::{AtomicU32, Ordering}, mpsc::SyncSender}};

const FIRST: u32 = 0x0800_0000;
const END: u32 = 0x0900_0000;
static IDS: AtomicU32 = AtomicU32::new(FIRST);
const PAN: [ZoomControl; 4] = [ZoomControl::Left, ZoomControl::Right, ZoomControl::Up, ZoomControl::Down];

// Enter (or Retry in a failed detail visit), Fit, Left, Right, Up, Down. A block identifies one offered view;
// do not reuse the last block on exhaustion, even in another Activity.
#[derive(Clone, Copy, PartialEq, Eq)]
struct Block(u32);
impl Block {
    fn take(next: &AtomicU32) -> Option<Self> {
        next.fetch_update(Ordering::Relaxed, Ordering::Relaxed, |v|
            (FIRST..=END-6).contains(&v).then(|| v+6)).ok().map(Self)
    }
    fn id(self, offset: u32) -> ActionId { ActionId(self.0+offset) }
}

#[derive(Clone, Copy, PartialEq)]
struct Offer { source: ZoomSource, layout: ZoomLayout, block: Block, mask: u8 }
impl Offer {
    // Authorize only enabled, nonempty buttons in the tree actually submitted.
    fn declared(mut self, root: &Node<'_>) -> Self {
        fn bits(n: &Node<'_>, base: u32) -> u8 {
            if n.bounds.right <= n.bounds.left || n.bounds.bottom <= n.bounds.top { return 0; }
            match &n.content {
                Content::Button { action, enabled: true, .. } => action.0.checked_sub(base)
                    .filter(|&i| i < 6).map_or(0, |i| 1 << i),
                Content::Frame { children } | Content::PassThroughFrame { children } =>
                    children.iter().fold(0, |bits_so_far, child| bits_so_far | bits(child, base)),
                _ => 0,
            }
        }
        self.mask &= bits(root, self.block.0);
        self
    }
    fn offset(self, id: ActionId) -> Option<usize> {
        let offset = id.0.checked_sub(self.block.0)?;
        (offset < 6 && self.mask & (1 << offset) != 0).then_some(offset as usize)
    }
}

enum Stage { Blank, Working, Image(Arc<ZoomImage>), Retryable, Failed }
struct Visit {
    req: ZoomRequest, layout: ZoomLayout, block: Block, stage: Stage,
    // Last mounted point for an interrupted pan or resize. Never checkpoint
    // the requested pose until the new image has actually been shown.
    last_displayed: Option<ZoomAnchor>,
}
#[derive(Clone, Copy)]
struct Checkpoint { source: ZoomSource, anchor: ZoomAnchor, controls: Block }

impl Checkpoint {
    fn capture(layout: ZoomLayout, req: ZoomRequest) -> Option<Self> {
        Some(Self { source: req.source, anchor: layout.anchor(req.source, req.pose)?, controls: Block::take(&IDS)? })
    }

    fn restore(self, layout: ZoomLayout, admitted: ZoomSource) -> Option<Visit> {
        let pose = layout.restore(admitted, self.anchor)?;
        Visit::pending(layout, admitted, pose, Some(self.anchor))
    }
}

impl Visit {
    fn pending(layout: ZoomLayout, source: ZoomSource, pose: ZoomPose,
        last_displayed: Option<ZoomAnchor>) -> Option<Self> {
        let plan = layout.measure(source, pose)?;
        let block = Block::take(&IDS)?;
        let req = ZoomRequest { id: u64::from(block.0), source, pose, plan };
        req.valid().then_some(Self { req, layout, block, stage: Stage::Blank, last_displayed })
    }

    fn pan_from(layout: ZoomLayout, shown: ZoomRequest, direction: ZoomControl) -> Option<Self> {
        let next = layout.pan(shown.source, shown.pose, direction)?;
        Self::pending(layout, shown.source, next, Some(layout.anchor(shown.source, shown.pose)?))
    }

    fn checkpoint_before_mount(&self) -> Option<Checkpoint> {
        if matches!(self.stage, Stage::Failed | Stage::Retryable) { return None; }
        Some(Checkpoint { source: self.req.source, anchor: self.last_displayed?, controls: Block::take(&IDS)? })
    }
}

#[derive(Clone, Copy, PartialEq)]
enum Flight { Rendering(ZoomRequest), Promoting(ZoomCandidate), Discarding(ZoomRequest) }

#[derive(Default)]
pub(super) struct ZoomRoute {
    interest: Option<super::zoom_capacity::Interest>,
    fit_not_restored: Cell<bool>,
    host: Option<(std::rc::Rc<Gate>, ServiceWake)>,
    layout: Option<ZoomLayout>,
    config: Option<(IRect, u32, u32)>,
    offered: Cell<Option<Offer>>,
    host_failed: Cell<Option<u64>>,
    visit: Option<Visit>,
    // Only camera coordinates survive a resize, never a worker reservation.
    checkpoint: Option<Checkpoint>,
    flight: Option<Flight>,
}

impl ZoomRoute {
    pub(super) fn with_interest(interest: super::zoom_capacity::Interest) -> Self {
        Self { interest: Some(interest), ..Self::default() }
    }
    pub(super) fn attach(&mut self, gate: std::rc::Rc<Gate>, wake: ServiceWake) { self.host = Some((gate, wake)); }
    pub(super) fn geometry(&mut self, bounds: IRect, scales: Option<(f32, f32)>) {
        let key = scales.map(|(density, font)| (bounds, density.to_bits(), font.to_bits()));
        if self.config != key {
            self.retire_offer();
            let next = scales.and_then(|(density, font)| ZoomLayout::new(bounds, density, font));
            // A zero-area measurement is not a switch to compact Fit. Keep only
            // the last displayed source point, never a crop or an input offer.
            let unmeasured = bounds.left == 0 && bounds.top == 0 && bounds.right >= 0 && bounds.bottom >= 0
                && (bounds.right == 0 || bounds.bottom == 0)
                && scales.is_some_and(|(d, f)| d.is_finite() && d > 0.0 && f.is_finite() && f > 0.0);
            if !unmeasured {
                self.checkpoint = self.checkpoint.take().and_then(|c| {
                    next?;
                    Some(Checkpoint { controls: Block::take(&IDS)?, ..c })
                });
            }
            if let Some(mut v) = self.visit.take()
                && (next.is_some() || unmeasured)
                && let Some((gate, _)) = &self.host
                && !gate.uncertain()
                && self.host_failed.get() != Some(v.req.id)
            {
                let mounted = self.flight.is_none() && matches!(&v.stage, Stage::Image(im) if gate.showing(im));
                if !mounted {
                    if !matches!(self.flight, Some(Flight::Discarding(_))) {
                        self.checkpoint = v.checkpoint_before_mount();
                    }
                } else if next == Some(v.layout) {
                    // The pixel geometry is identical. Keep the exact admitted
                    // image, but a callback from the old layout must not act.
                    if let Some(block) = Block::take(&IDS) {
                        v.block = block;
                        self.visit = Some(v);
                    }
                } else {
                    self.checkpoint = Checkpoint::capture(v.layout, v.req);
                }
            }
            self.layout = next;
            self.config = key;
            // Do not release the worker's flight. The original reply alone settles it.
        }
    }
    pub(super) fn retire_offer(&self) {
        self.offered.set(None);
        if let Some(i) = &self.interest { i.disarm(); }
    }
    pub(super) fn active(&self) -> bool { self.visit.is_some() }
    pub(super) fn blocks_base(&self) -> bool {
        self.active() || self.flight.is_some() || self.host.as_ref().is_some_and(|(g,_)| g.blocked())
    }
    // Leaving detail, dropping a flight or receiving a service wake does not
    // restore the pager. Unmask it only after submitting the ordinary page.
    pub(super) fn await_fit_submit(&self) { self.fit_not_restored.set(true); }
    pub(super) fn confirm_fit_submit(&self) { self.fit_not_restored.set(false); }

    pub(super) fn redraw(&self) -> bool {
        let mount = self.host.as_ref().is_some_and(|(g,_)| g.take_redraw());
        self.interest.as_ref().is_some_and(|i| i.take_redraw()) || mount
    }

    pub(super) fn activate<I>(&mut self, page: &PdfPage<I>, action: ActionId) -> Option<bool> {
        // Even a stale zoom ID must not pump unrelated waiting base demand.
        if !(FIRST..END).contains(&action.0) { return (self.fit_not_restored.get() || self.blocks_base()).then_some(false); }
        Some(self.accept_action(page, action).unwrap_or(false))
    }
    fn waiting_for_restore<I>(&self, page: &PdfPage<I>, c: Checkpoint) -> bool {
        match page.reflow_base(c.source) {
            ReflowBase::Waiting => true,
            ReflowBase::Ready(_) => self.flight.is_some(),
            ReflowBase::Lost => false,
        }
    }
    fn accept_action<I>(&mut self, page: &PdfPage<I>, id: ActionId) -> Option<bool> {
        let offer = self.offered.get()?;
        let offset = offer.offset(id)?;
        if let Some(c) = self.checkpoint {
            if offset != 1 || c.controls != offer.block || self.layout != Some(offer.layout)
                || !self.waiting_for_restore(page, c) { return None; }
            self.checkpoint = None;
            self.retire_offer();
            return Some(true);
        }
        if self.layout != Some(offer.layout) || page.zoom_source() != Some(offer.source) { return None; }
        if offset == 0 && !self.interest.as_ref()?.solo() { return None; }
        self.apply_offer(offer, offset)
    }

    // Once the offer and capacity have been checked, input changes only the visit.
    fn apply_offer(&mut self, offer: Offer, offset: usize) -> Option<bool> {
        let visit = match (&self.visit, offset) {
            (None, 0) if self.flight.is_none() && !self.blocks_base() =>
                Visit::pending(offer.layout, offer.source, ZoomPose::CENTER, None)?,
            (Some(v), 0) if v.block == offer.block && matches!(v.stage, Stage::Retryable)
                && self.flight.is_none() && self.host_failed.get() != Some(v.req.id)
                && !self.host.as_ref().is_some_and(|(gate, _)| gate.uncertain()) =>
                    Visit::pending(offer.layout, offer.source, v.req.pose, None)?,
            (Some(v), 1) if v.block == offer.block => {
                self.offered.set(None); self.visit = None; return Some(true);
            }
            (Some(v), 2..=5) if v.block == offer.block => {
                let Stage::Image(image) = &v.stage else { return None };
                if !self.host.as_ref()?.0.showing(image) { return None; }
                Visit::pan_from(offer.layout, v.req, PAN[offset-2])?
            }
            _ => return None,
        };
        self.await_fit_submit();
        self.offered.set(None);
        self.visit = Some(visit);
        Some(true)
    }

    fn current(&self, source: Option<ZoomSource>, req: ZoomRequest) -> bool {
        self.visit.as_ref().is_some_and(|v| v.req == req && self.layout == Some(v.layout)
            && source == Some(req.source))
    }

    // Resolve after the base viewport/appearance is current, or synchronously
    // during a font-only reflow. This never pumps a worker or spends mount credit.
    pub(super) fn restore_checkpoint<I>(&mut self, page: &PdfPage<I>) {
        let Some(c) = self.checkpoint.take() else { return };
        if !self.interest.as_ref().is_some_and(|i| i.solo())
            || self.host.as_ref().is_none_or(|(gate, _)| gate.uncertain())
            || self.host_failed.get() == Some(u64::from(c.controls.0)) { return; }
        match (self.layout, page.reflow_base(c.source)) {
            (Some(layout), ReflowBase::Ready(admitted)) if self.flight.is_none() => {
                self.visit = c.restore(layout, admitted);
                self.offered.set(None);
            }
            (_, ReflowBase::Ready(_) | ReflowBase::Waiting) => self.checkpoint = Some(c),
            (_, ReflowBase::Lost) => {}
        }
    }

    pub(super) fn pump<I>(&mut self, page: &mut PdfPage<I>, send: &SyncSender<Work>) -> Result<(), &'static str> {
        self.restore_checkpoint(page);
        if self.visit.as_ref().is_some_and(|v| !self.current(page.zoom_source(), v.req)) {
            self.visit = None; self.offered.set(None);
        }
        let Some(v) = self.visit.as_mut() else { return Ok(()) };
        if self.host_failed.get() == Some(v.req.id) {
            v.stage = Stage::Failed;
            return Ok(());
        }
        if self.flight.is_some() || !matches!(v.stage, Stage::Blank) { return Ok(()); }
        // A retired route can still own a worker raster. Do not add detail work
        // until only this route owns a worker slot.
        if !self.interest.as_ref().is_some_and(|i| i.solo()) { v.stage = Stage::Failed; return Ok(()); }
        let (gate,wake) = self.host.as_ref().ok_or(super::UNAVAILABLE)?;
        let Some(credit) = gate.credit(v.req.id, wake) else { return Ok(()) };
        // Credit alone owns no pixels. Retire the adjacent lease before the
        // worker can receive this job, not while a blank visit is still waiting.
        page.release_zoom_neighbor();
        send.try_send(Work::Zoom(ZoomWork::Render(v.req, credit))).map_err(|_| super::UNAVAILABLE)?;
        self.flight = Some(Flight::Rendering(v.req));
        v.stage = Stage::Working;
        Ok(())
    }

    pub(super) fn complete(&mut self, source: Option<ZoomSource>, reply: ZoomReply, send: &SyncSender<Work>)
        -> Result<bool, &'static str>
    {
        match reply {
            ZoomReply::Rendered(r, result) if self.flight == Some(Flight::Rendering(r)) => {
                let current = self.current(source, r) && self.host_failed.get() != Some(r.id);
                // An interrupted pan or resize can have a checkpoint while this
                // flight is outstanding. A failure is not permission to render again.
                if self.checkpoint.is_some() && !matches!(&result, Ok(c) if c.request == r && c.admitted()) {
                    self.checkpoint = None;
                }
                let cmd = match result {
                    Ok(c) if current && c.request == r && c.admitted() => {
                        self.flight = Some(Flight::Promoting(c)); ZoomWork::Promote(c)
                    }
                    Ok(_) => { self.flight = Some(Flight::Discarding(r)); ZoomWork::Discard(r) }
                    Err(error) => {
                        self.flight = None;
                        if current {
                            self.visit.as_mut().unwrap().stage = match error {
                                ZoomRenderFailure::Retryable => Stage::Retryable,
                                ZoomRenderFailure::Terminal(_) => Stage::Failed,
                            };
                        }
                        return Ok(true);
                    }
                };
                send.try_send(Work::Zoom(cmd)).map_err(|_| super::UNAVAILABLE)?;
            }
            ZoomReply::Promoted(r, result) if matches!(self.flight, Some(Flight::Promoting(c)) if c.request == r) => {
                let Some(Flight::Promoting(candidate)) = self.flight.take() else { unreachable!() };
                if self.checkpoint.is_some() && !matches!(&result, Ok(im) if im.request == r && im.bytes == candidate.bytes) {
                    self.checkpoint = None;
                }
                if self.current(source,r) && self.host_failed.get() != Some(r.id) {
                    self.visit.as_mut().unwrap().stage = match result {
                        Ok(image) if image.request == r && image.bytes == candidate.bytes =>
                            Stage::Image(Arc::new(image)),
                        _ => Stage::Failed,
                    };
                }
            }
            ZoomReply::Discarded(r) if self.flight == Some(Flight::Discarding(r)) => {
                self.flight = None;
                if self.current(source,r) { self.visit.as_mut().unwrap().stage = Stage::Failed; }
            }
            _ => return Ok(false),
        }
        Ok(true)
    }

    // Return None only if this projection never consumed the frame callback.
    pub(super) fn view<E>(&self, page:&PdfPage, bounds:IRect, density:f32, font:f32,
        draw: impl FnOnce(&Node<'_>)->Result<(),E>) -> Option<Result<(),E>> {
        let (gate,wake) = self.host.as_ref()?;
        let previous = self.offered.take();
        if let Some(i) = &self.interest { i.disarm(); }
        let layout = self.layout.filter(|_| self.config == Some((bounds,density.to_bits(),font.to_bits())));
        if let Some(v) = &self.visit && layout == Some(v.layout) && self.current(page.zoom_source(),v.req) {
            let mut mask = 2;
            let mut pan = [None;4];
            let (stage,actual,wait) = match &v.stage {
                _ if gate.uncertain() || self.host_failed.get() == Some(v.req.id) => (ZoomStage::Failed, None, None),
                Stage::Blank => (ZoomStage::Loading, None, Some((v.req.id,wake))),
                Stage::Working => (ZoomStage::Loading, None, None),
                Stage::Retryable if self.interest.as_ref().is_some_and(|i| i.solo_or_arm()) => {
                    mask |= 1;
                    (ZoomStage::Retry { page: v.req.source.page, plan: v.req.plan, action: v.block.id(0), scales: (density, font) }, None, None)
                }
                Stage::Retryable | Stage::Failed => (ZoomStage::Failed, None, None),
                Stage::Image(im) => {
                    for (i,&direction) in PAN.iter().enumerate() {
                        if v.layout.pan(v.req.source, v.req.pose, direction).is_some() {
                            mask |= 1 << (2+i);
                            pan[i] = Some(v.block.id(2+i as u32));
                        }
                    }
                    (ZoomStage::Displayed {page:v.req.source.page,plan:v.req.plan,image:&im.image,update:ZoomUpdate::Idle}, Some(im), None)
                }
            };
            let offered = Offer {source:v.req.source, layout:v.layout, block:v.block, mask};
            return Some(v.layout.with_node(page.home, ZoomActions { fit:v.block.id(1),pan }, stage,
                Node::android_bitmap, |root| {
                    let offered = offered.declared(root);
                    let submitted = gate.present(root,actual,wait,Some(wake),|| draw(root));
                    if matches!(submitted, Some(Ok(()))) { self.offered.set(Some(offered)); }
                    if matches!(submitted, Some(Err(_))) { self.host_failed.set(Some(v.req.id)); }
                    submitted.unwrap_or(Ok(()))
                }));
        }
        if let (Some(c), Some(layout)) = (self.checkpoint, layout)
            && self.waiting_for_restore(page, c)
        {
            // Leave base dispatch unblocked after the old crop detaches. Back
            // and an explicitly cancellable Fit stay visible; no region credit
            // is requested until the replacement whole-page receipt is installed.
            let offer = Offer { source: c.source, layout, block: c.controls, mask: 2 };
            return Some(layout.with_node(page.home, ZoomActions { fit: c.controls.id(1), pan: [None;4] },
                ZoomStage::Loading, Node::android_bitmap, |root| {
                    let submitted = gate.present(root, None, None, Some(wake), || draw(root));
                    if matches!(submitted, Some(Ok(()))) { self.offered.set(Some(offer.declared(root))); }
                    if matches!(submitted, Some(Err(_))) { self.host_failed.set(Some(u64::from(c.controls.0))); }
                    submitted.unwrap_or(Ok(()))
                }));
        }
        if gate.blocked() {
            self.await_fit_submit();
            // The model may already be back on Fit while the native root still
            // contains a crop. Do not declare an image before the blank barrier.
            let h = bounds.bottom.clamp(0, (56.0*density).max(1.0) as i32);
            let kids = [
                ui!(button(IRect::new(0,0,bounds.right,h), None, "Back",page.home,true)),
                ui!(text(IRect::new(0,h,bounds.right,bounds.bottom), None, "Returning to fit page…")),
            ];
            let n=ui!(frame(bounds,None,&kids));
            return Some(gate.present(&n,None,None,Some(wake),||draw(&n)).unwrap_or(Ok(())));
        }
        Some(page.with_node(bounds,density,font,|root| {
            let entry = if !self.blocks_base() && let (Some(source), Some(layout)) = (page.zoom_source(),layout)
                && layout.measure(source, ZoomPose::CENTER).is_some()
                && let Some(slot) = fit_entry(root,layout)
                && self.interest.as_ref().is_some_and(|i| i.solo_or_arm())
                && let Some(block) = previous.filter(|o| o.source == source && o.layout == layout && o.mask == 1)
                    .map(|o| o.block).or_else(||Block::take(&IDS))
            { Some((slot, Offer{source,layout,block,mask:1})) } else { None };
            with_stable_fit_zoom_node(root, entry.map(|(slot,o)| (slot,o.block.id(0))), |node| {
                let offer = entry.map(|(_,o)| o.declared(node)).filter(|o| o.mask != 0);
                let submitted = gate.present(node,None,None,Some(wake),|| draw(node));
                if matches!(submitted,Some(Ok(()))) {
                    self.confirm_fit_submit();
                    self.offered.set(offer);
                }
                submitted.unwrap_or(Ok(()))
            })
        }))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn request(b: Block) -> (ZoomLayout, ZoomRequest) {
        use crate::{reader::{ReaderRasters,RenderScope},platform_contract::{Command,ContentUri,PlatformOwner}};
        use smallthingz_native_ui::alldoc::pdf::{PageMetrics,RasterPlan};
        let mut owner = PlatformOwner::new().unwrap();
        let effect = owner.request(Command::OpenRead(ContentUri::parse("content://test/pdf").unwrap())).unwrap();
        let document = owner.dispatch(effect).unwrap().0;
        let mut rasters = ReaderRasters::open(RenderScope{document:1,lease:1,generation:0},0);
        let base = rasters.begin_base(0).unwrap();
        assert!(rasters.finish_base(base,true));
        let metrics=PageMetrics::new(600,800).unwrap();
        let base_size=RasterPlan::whole(metrics,450).unwrap().size();
        let source=ZoomSource{document,base,page:0,epoch:1,metrics,base_size,
            base_bytes:(base_size.pixel_count()*4) as u32,fit:(450,600)};
        let layout=ZoomLayout::new(IRect::new(0,0,1144,1092),2.0,1.0).unwrap();
        let pose=ZoomPose::CENTER;
        (layout, ZoomRequest{id:u64::from(b.0),source,pose,plan:layout.measure(source,pose).unwrap()})
    }

    #[test]
    fn returning_from_undispatched_zoom_keeps_the_installed_adjacent_page() {
        use super::super::pdf_page::adjacent_office_pair;
        use std::sync::mpsc::{sync_channel, TryRecvError};

        let (mut page, a, b) = adjacent_office_pair();
        let source = page.zoom_source().unwrap();
        assert_eq!((source.page, source.base, source.fit), (b.page, b.ticket, (450, 600)));
        let layout = ZoomLayout::new(IRect::new(0, 0, 1144, 1092), 2.0, 1.0).unwrap();
        let mut route = ZoomRoute { layout: Some(layout), ..Default::default() };
        // Start at the accepted Fit-view Enter boundary; no fabricated Android wake or bitmap.
        let enter = Offer { source, layout, block: Block(FIRST), mask: 1 };
        assert_eq!(route.apply_offer(enter, enter.offset(enter.block.id(0)).unwrap()), Some(true));
        let block = route.visit.as_ref().unwrap().block;
        let (tx, rx) = sync_channel(1);
        // No solo interest at dispatch: real pump fails the visit before any region credit.
        assert!(route.pump(&mut page, &tx).is_ok());
        assert!(matches!(&route.visit.as_ref().unwrap().stage, Stage::Failed));
        assert!(matches!(rx.try_recv(), Err(TryRecvError::Empty)));
        assert_eq!(page.zoom_source(), Some(source));
        let fit = block.id(1);
        let offered = Offer { source, layout, block, mask: 2 };
        let declared = layout.with_node(ActionId(9), ZoomActions { fit, pan: [None;4] },
            ZoomStage::<u8>::Failed, |_, _| panic!("failed visit cannot draw detail"),
            |root| offered.declared(root));
        assert_eq!(declared.offset(fit), Some(1));
        route.offered.set(Some(declared)); // Declaration/owner control, not a native submission.
        assert_eq!(route.activate(&page, fit), Some(true));
        let previous = page.pager_actions()[0];
        assert_eq!(route.activate(&page, previous), Some(false)); // Still awaiting ordinary Fit.
        route.confirm_fit_submit(); // Exercise the reducer after its normal Fit-ack boundary.
        assert_eq!(route.activate(&page, previous), None);
        assert!(page.navigate(previous));
        assert!(page.take_request().is_none()); // Original A, no replacement Work::Render.
        let shown = page.zoom_source().unwrap();
        assert_eq!((shown.document, shown.page, shown.base, shown.epoch),
            (a.document, a.page, a.ticket, source.epoch));
    }

    #[test]
    fn camera_checkpoint_requires_the_same_installed_base_after_translation() {
        let (mut page, _, _) = super::super::pdf_page::adjacent_office_pair();
        let source = page.zoom_source().unwrap();
        let (old, mut req) = request(Block::take(&IDS).unwrap());
        req.source = source;
        req.pose = old.pan(source, ZoomPose::CENTER, ZoomControl::Up).unwrap();
        req.plan = old.measure(source, req.pose).unwrap();
        page.set_viewport(1208, 1092, 2.0);
        let current = page.zoom_source().unwrap();
        assert!(current.epoch > source.epoch);
        let next = ZoomLayout::new(IRect::new(0, 0, 1208, 1092), 2.0, 1.0).unwrap();
        let ReflowBase::Ready(admitted) = page.reflow_base(source) else { panic!("missing retained base") };
        let visit = Checkpoint::capture(old, req).unwrap().restore(next, admitted).unwrap();
        assert!(visit.req.id > req.id && matches!(visit.stage, Stage::Blank));
        assert_eq!((visit.req.source, visit.req.plan.region), (current, req.plan.region));
        assert!(matches!(page.reflow_base(ZoomSource { epoch: current.epoch + 1, ..current }), ReflowBase::Lost));
        let (_, foreign) = request(Block::take(&IDS).unwrap());
        assert!(matches!(page.reflow_base(foreign.source), ReflowBase::Lost));
        page.set_viewport(1208, 942, 2.0);
        assert!(page.zoom_source().is_none()); // Replacement fit still needs the original worker.
    }

    #[test]
    fn empty_measurement_retires_actions_but_compact_fit_abandons_the_camera() {
        let (layout, req) = request(Block::take(&IDS).unwrap());
        let c = Checkpoint::capture(layout, req).unwrap();
        for (bounds, scales, keep) in [
            (IRect::new(0,0,0,900), Some((2.,1.)), true),
            (IRect::new(0,0,1144,0), Some((2.,1.)), true),
            (IRect::new(0,0,100,90), Some((2.,1.)), false),
            (IRect::new(0,0,0,0), None, false),
            (IRect::new(0,0,0,0), Some((2.,f32::NAN)), false),
        ] {
            let mut z = ZoomRoute { layout: Some(layout), checkpoint: Some(c),
                config: Some((IRect::new(0,0,1144,1092),2f32.to_bits(),1f32.to_bits())), ..Default::default() };
            z.offered.set(Some(Offer { source: req.source, layout, block: c.controls, mask: 2 }));
            z.geometry(bounds, scales);
            assert!(z.offered.get().is_none() && z.layout.is_none() && !z.blocks_base());
            assert_eq!(z.checkpoint.is_some(), keep);
            z.geometry(IRect::new(0,0,1144,1092), Some((2.,1.)));
            assert_eq!(z.checkpoint.is_some_and(|next| next.controls != c.controls), keep);
        }
    }

    #[test]
    fn interrupted_restore_keeps_the_displayed_point_not_the_intermediate_projection() {
        let block = Block::take(&IDS).unwrap();
        let (old, mut req) = request(block);
        req.pose = old.pan(req.source, req.pose, ZoomControl::Down).unwrap();
        req.plan = old.measure(req.source, req.pose).unwrap();
        let saved = Checkpoint::capture(old, req).unwrap();
        // This tall projection would show the whole page. It has not been submitted.
        let tall = ZoomLayout::new(IRect::new(0,0,1144,2400),2.,1.).unwrap();
        let mut v = saved.restore(tall, req.source).unwrap();
        let recentered = Checkpoint::capture(tall, v.req).unwrap().restore(old, req.source).unwrap();
        assert_ne!(recentered.req.plan, req.plan);
        let interrupted = v.checkpoint_before_mount().unwrap();
        assert_eq!(interrupted.restore(old, req.source).unwrap().req.plan, req.plan);
        assert!(interrupted.controls != v.block && interrupted.controls != saved.controls);
        v.stage = Stage::Retryable;
        assert!(v.checkpoint_before_mount().is_none());
        v.stage = Stage::Working;
        v.last_displayed = None;
        assert!(v.checkpoint_before_mount().is_none()); // An initial Zoom or a Retry has no prior displayed crop.
    }

    #[test]
    fn interrupted_pan_keeps_the_shown_crop_until_its_successor_is_mounted() {
        let (layout, mut shown) = request(Block::take(&IDS).unwrap());
        shown.pose = layout.pan(shown.source, shown.pose, ZoomControl::Down).unwrap();
        shown.plan = layout.measure(shown.source, shown.pose).unwrap();
        let mut pan = Visit::pan_from(layout, shown, ZoomControl::Up).unwrap();
        assert_ne!(pan.req.plan, shown.plan);
        for stage in [Stage::Blank, Stage::Working] {
            pan.stage = stage;
            let saved = pan.checkpoint_before_mount().unwrap();
            let resumed = saved.restore(layout, shown.source).unwrap();
            assert_eq!(resumed.req.plan, shown.plan);
            assert!(resumed.req.id > pan.req.id);
        }
        for stage in [Stage::Retryable, Stage::Failed] {
            pan.stage = stage;
            assert!(pan.checkpoint_before_mount().is_none());
        }
    }

    #[test]
    fn waiting_fit_can_cancel_only_its_own_replacement() {
        let (mut page, _, _) = super::super::pdf_page::adjacent_office_pair();
        let source = page.zoom_source().unwrap();
        let (old, mut req) = request(Block::take(&IDS).unwrap());
        req.source = source;
        req.plan = old.measure(source, req.pose).unwrap();
        let c = Checkpoint::capture(old, req).unwrap();
        let layout = ZoomLayout::new(IRect::new(0,0,1144,1292), 2.0, 1.0).unwrap();
        page.set_viewport(1144,1292,2.0);
        let offer = Offer { source, layout, block: c.controls, mask: 2 };
        let mut z = ZoomRoute { checkpoint: Some(c), layout: Some(layout), ..Default::default() };
        z.offered.set(Some(offer)); // Reducer boundary; native submission is checked separately.
        let (foreign, _, _) = super::super::pdf_page::adjacent_office_pair();
        let fit = c.controls.id(1);
        assert_eq!(z.activate(&foreign, fit), Some(false));
        assert!(z.checkpoint.is_some() && !z.blocks_base());
        assert_eq!(z.activate(&page, fit), Some(true));
        assert!(z.checkpoint.is_none());
        assert_eq!(z.activate(&page, fit), Some(false));
    }

    #[test]
    fn abandoned_region_cannot_promote_or_release_a_newer_flight() {
        use std::sync::mpsc::{sync_channel,TryRecvError};
        let b=Block(FIRST); let (layout,r)=request(b);
        let (_,foreign)=request(Block(FIRST+6));
        let c=ZoomCandidate{request:r,bytes:(r.plan.size.pixel_count()*4) as u32};
        let (tx,rx)=sync_channel(1);
        let mut z=ZoomRoute{layout:Some(layout),visit:Some(Visit{layout,req:r,block:b,stage:Stage::Working,last_displayed:None}),
            flight:Some(Flight::Rendering(r)),..Default::default()};
        assert!(!z.complete(Some(r.source),ZoomReply::Discarded(foreign),&tx).unwrap());
        assert!(matches!(rx.try_recv(),Err(TryRecvError::Empty)));
        z.geometry(IRect::new(0,0,1146,1092),Some((2.0,1.0)));
        assert!(z.complete(Some(r.source),ZoomReply::Rendered(r,Ok(c)),&tx).unwrap());
        assert!(matches!(rx.try_recv(),Ok(Work::Zoom(ZoomWork::Discard(held))) if held==r));
        assert!(!z.complete(Some(r.source),ZoomReply::Discarded(foreign),&tx).unwrap());
        assert!(z.flight==Some(Flight::Discarding(r)));
        assert!(z.complete(Some(r.source),ZoomReply::Discarded(r),&tx).unwrap());
        assert!(z.flight.is_none() && !z.active());
        assert!(!z.complete(None,ZoomReply::Rendered(r,Ok(c)),&tx).unwrap());
        assert!(matches!(rx.try_recv(),Err(TryRecvError::Empty)));
    }

    #[test]
    fn promotion_is_single_use_and_oversize_candidate_is_discarded() {
        use std::sync::mpsc::{sync_channel,TryRecvError};
        let b=Block(FIRST); let (layout,r)=request(b);
        for valid in [false,true] {
            let c=ZoomCandidate{request:r,bytes:if valid {(r.plan.size.pixel_count()*4) as u32} else {u32::MAX}};
            let (tx,rx)=sync_channel(1);
            let mut z=ZoomRoute{layout:Some(layout),visit:Some(Visit{layout,req:r,block:b,stage:Stage::Working,last_displayed:None}),
                flight:Some(Flight::Rendering(r)),..Default::default()};
            assert!(z.complete(Some(r.source),ZoomReply::Rendered(r,Ok(c)),&tx).unwrap());
            match rx.try_recv().unwrap() {
                Work::Zoom(ZoomWork::Promote(held)) => assert!(valid && held==c),
                Work::Zoom(ZoomWork::Discard(held)) => assert!(!valid && held==r),
                _=>panic!("unexpected raster command"),
            }
            assert!(!z.complete(Some(r.source),ZoomReply::Rendered(r,Ok(c)),&tx).unwrap());
            let reply=if valid {ZoomReply::Promoted(r,Err("Transfer failed."))} else {ZoomReply::Discarded(r)};
            assert!(z.complete(Some(r.source),reply,&tx).unwrap());
            assert!(matches!(z.visit.unwrap().stage,Stage::Failed));
            assert!(matches!(rx.try_recv(),Err(TryRecvError::Empty)));
        }
    }

    #[test]
    fn explicit_region_retry_preserves_the_panned_crop_without_reusing_its_request() {
        use smallthingz_native_ui::alldoc::pdf::Error;
        use std::sync::mpsc::{sync_channel, TryRecvError};
        let block = Block::take(&IDS).unwrap();
        let (layout, mut r) = request(block);
        r.pose = layout.pan(r.source, r.pose, ZoomControl::Up).unwrap();
        r.plan = layout.measure(r.source, r.pose).unwrap();
        let visit = Visit { layout, req: r, block, stage: Stage::Working, last_displayed: None };
        let mut z = ZoomRoute { layout: Some(layout), visit: Some(visit),
            flight: Some(Flight::Rendering(r)), ..Default::default() };
        let retry = Offer { source: r.source, layout, block, mask: 3 };
        let (tx, rx) = sync_channel(1);
        assert!(z.apply_offer(retry, 0).is_none()); // An in-flight render cannot be retried.
        assert!(z.complete(Some(r.source), ZoomReply::Rendered(r,
            Err(ZoomRenderFailure::region(Error::RenderFailed))), &tx).unwrap());
        assert!(matches!(rx.try_recv(), Err(TryRecvError::Empty)));
        assert_eq!(z.apply_offer(retry, 0), Some(true));
        let next = z.visit.as_ref().unwrap().req;
        assert!(next.id > r.id);
        assert_eq!((next.source, next.pose, next.plan), (r.source, r.pose, r.plan));
        assert!(matches!(z.visit.as_ref().unwrap().stage, Stage::Blank));
        assert!(z.apply_offer(retry, 0).is_none());
        assert!(!z.complete(Some(r.source), ZoomReply::Discarded(r), &tx).unwrap());
        assert!(matches!(rx.try_recv(), Err(TryRecvError::Empty))); // New blank still needs mount credit.
    }

    #[test]
    fn detail_retry_is_not_a_recovery_for_denial_cancellation_or_broken_receipts() {
        use smallthingz_native_ui::alldoc::pdf::Error;
        for (error, retry) in [(Error::RenderFailed, true), (Error::OutOfMemory, true),
            (Error::Cancelled, false), (Error::Unavailable, false), (Error::ProtectedOrDenied, false),
            (Error::CloseFailed, false), (Error::InvalidRaster, false), (Error::PageOutOfRange, false)] {
            assert_eq!(matches!(ZoomRenderFailure::region(error), ZoomRenderFailure::Retryable), retry);
        }
    }

    #[test]
    fn an_action_block_cannot_wrap_or_authorize_another_offer() {
        let n=AtomicU32::new(END-12);
        let a=Block::take(&n).unwrap(); let b=Block::take(&n).unwrap();
        assert_ne!(a.id(5),b.id(0));
        assert_eq!(b.id(5).0,END-1);
        assert!(Block::take(&n).is_none());
        assert!(Block::take(&n).is_none());
    }
}
