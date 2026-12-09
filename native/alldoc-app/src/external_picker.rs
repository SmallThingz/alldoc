//! One foreground Open command. Each route owns its mailbox, request guard and
//! tickets; workers never look up a current Activity, route, URI, or selection.
#[cfg(feature = "external-pdf-reader")]
mod accepted_input;
#[cfg(feature = "external-pdf-page")]
mod pdf_page;
#[cfg(feature = "external-pdf-page")]
mod pdf_error;
#[cfg(feature = "external-pdf-page")]
mod pdf_session;
#[cfg(feature = "external-pdf-page")]
mod pdf_cleanup;
#[cfg(feature = "external-pdf-page")]
mod pdf_jobs;
#[cfg(feature = "external-pdf-owned-input")]
mod pdf_call_scope;
#[cfg(feature = "external-pdf-owned-input")]
pub(crate) mod pdf_owned_input;
#[cfg(feature = "external-pdf-zoom")]
mod pdf_zoom;
#[cfg(feature = "external-pdf-zoom")]
mod zoom_route;
#[cfg(feature = "external-pdf-zoom")]
mod zoom_capacity;
#[cfg(feature = "external-pdf-zoom")]
use zoom_capacity::CapacitySlot as Slot;
#[cfg(feature = "external-pdf-zoom")]
pub(crate) mod zoom_mount;
#[cfg(feature = "external-pdf-zoom")]
mod zoom_worker;
#[cfg(feature = "external-pdf-page")]
use pdf_page::{BaseRequest, Candidate, PdfPage, PreparedBase, Promotion};
#[cfg(all(feature = "external-pdf-reader", not(feature = "external-pdf-page")))]
mod pdf_info;
#[cfg(all(feature = "external-pdf-reader", not(feature = "external-pdf-page")))]
pub(crate) use pdf_info::Page;
#[cfg(feature = "external-pdf-reader")]
use smallthingz_native_ui::alldoc::pdf::{Cancellation as Stop, PdfService};

use crate::{
    document::{self, OpenError},
    platform_contract::{Command, ContentUri, HostError, HostReply, OfferedRead, PlatformOwner,
        ReadResource, Receipt, SafTarget, Selection, Ticket},
    reading_scene::Reader,
};
use native_ui::{android::ServiceWake, dsl::ActionId};
mod publication;
#[cfg(feature = "managed-document-editor")]
pub(crate) mod resumed;
use smallthingz_native_ui::saf::{
    self, DocumentPicker, PickCompletion, PickRequest, PickWaiter, ReadOffer, SelectedDocument,
};
use std::sync::{
    Arc, Mutex, TryLockError, Weak,
    atomic::Ordering,
    mpsc::{Receiver, SyncSender, sync_channel},
};

#[cfg(not(feature = "external-pdf-reader"))]
#[derive(Default)]
struct Stop(std::sync::atomic::AtomicBool);
#[cfg(not(feature = "external-pdf-reader"))]
impl Stop {
    fn cancel(&self) { self.0.store(true, Ordering::Release); }
    fn is_cancelled(&self) -> bool { self.0.load(Ordering::Acquire) }
}

const UNAVAILABLE: &str = "Document access is unavailable.";
const BUSY: &str = "Document access is busy. Try again later.";

// A remote provider may never return from open/read. Back must not join it,
// and repeatedly reopening must not create unbounded blocked native threads.
// Without regional rendering only the count is needed.
#[cfg(not(feature = "external-pdf-zoom"))]
static WORKERS: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);
#[cfg(not(feature = "external-pdf-zoom"))]
struct Slot;
#[cfg(not(feature = "external-pdf-zoom"))]
impl Slot {
    fn claim() -> Result<Self, &'static str> {
        WORKERS.fetch_update(Ordering::Relaxed, Ordering::Relaxed, |n| (n < 2).then(|| n + 1))
            .map(|_| Self).map_err(|_| BUSY)
    }
}
#[cfg(not(feature = "external-pdf-zoom"))]
impl Drop for Slot {
    fn drop(&mut self) { WORKERS.fetch_sub(1, Ordering::Relaxed); }
}

enum Work {
    #[cfg(feature = "managed-document-editor")]
    Resumed(Ticket, ContentUri, native_ui::android::ResumedDocumentWorkerPermit,
        native_ui::android::ResumedDocumentWork),
    #[cfg(feature = "external-pdf-zoom")]
    Zoom(zoom_worker::ZoomWork),
    #[cfg(feature = "managed-document-editor")]
    Indexed(Ticket, Arc<crate::managed_editor::IndexedInput>),
    Await(Ticket, PickWaiter),
    Open(Ticket, ContentUri, SelectedDocument),
    Parse(Ticket, ReadResource),
    #[cfg(feature = "external-pdf-page")]
    Render(BaseRequest),
    #[cfg(feature = "external-pdf-page")]
    Promote(Promotion),
    #[cfg(feature = "external-pdf-page")]
    Discard(BaseRequest),

}
#[cfg(feature = "external-pdf-page")]
struct OpenedPdf {
    count: u32,
    // Only the matching open receipt installs this immutable default snapshot.
    appearance: Option<crate::appearance::DocumentAppearance>,
}

enum Reply {
    #[cfg(feature = "external-pdf-zoom")]
    Zoom(zoom_worker::ZoomReply),
    #[cfg(feature = "external-pdf-page")]
    PdfRetired(Ticket, &'static str),
    #[cfg(feature = "external-pdf-page")]
    PdfOpened(Ticket, Result<OpenedPdf, &'static str>),
    #[cfg(feature = "external-pdf-page")]
    Rendered(BaseRequest, Result<Candidate, &'static str>),
    #[cfg(feature = "external-pdf-page")]
    Promoted(BaseRequest, Result<PreparedBase, &'static str>),
    #[cfg(feature = "external-pdf-page")]
    Discarded(BaseRequest),

    Pick(Ticket, PickCompletion),
    Open(HostReply),
    #[cfg(all(feature = "external-pdf-reader", not(feature = "external-pdf-page")))]
    Pdf(Ticket, Result<Page, &'static str>),
    Parse(Ticket, Result<Reader, &'static str>),
}
// After the picker returns, Opening and Parsing are one cancellable visit.
#[derive(Clone, Copy)]
struct Loading {
    ticket: Ticket,
    back: Option<std::num::NonZeroU32>, // System Back stays with the external caller for VIEW/SEND.
    home: ActionId, // The visible escape is local to this visit, including for incoming documents.
}

fn document_home_action() -> Result<ActionId, &'static str> {
    let [home] = crate::reading_scene::reader_actions().ok_or(UNAVAILABLE)?;
    Ok(home)
}

impl Loading {
    fn new(ticket: Ticket, back: Option<std::num::NonZeroU32>) -> Result<Self, &'static str> {
        Ok(Self { ticket, back, home: document_home_action()? })
    }

    fn internal(ticket: Ticket) -> Result<Self, &'static str> {
        Self::new(ticket, crate::platform_contract::new_back_owner())
    }
}

enum Phase {
    Picking(Ticket, PickRequest, ActionId),
    Opening(Loading),
    Parsing(Loading),
    #[cfg(feature = "external-pdf-page")]
    Pdf(Ticket, Box<PdfPage>),
}
impl Phase {
    fn loading_back(&self) -> Option<std::num::NonZeroU32> {
        match self {
            Self::Opening(visit) | Self::Parsing(visit) => visit.back,
            _ => None,
        }
    }
}
pub(crate) enum Progress {
    None, Changed, PickerCancelled, Open(Reader),
    #[cfg(all(feature = "external-pdf-reader", not(feature = "external-pdf-page")))]
    Pdf(Page),
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(crate) enum RecentKind { SemanticReader, OriginalPdfPage }

pub(crate) struct RecentSuccess {
    pub(crate) ticket: Ticket,
    pub(crate) uri: ContentUri,
    pub(crate) display_name: Option<String>,
    pub(crate) kind: RecentKind,
}

// Route-local, in-memory evidence only. A provider name is never a target
// and neither a successful open nor a later repick proves identical bytes.
enum Recent {
    Selecting(Option<ContentUri>),
    Accepted { ticket: Ticket, uri: ContentUri },
    #[cfg(feature = "managed-document-editor")]
    Indexed { ticket: Ticket, row: Arc<crate::managed_editor::IndexedInput> },
    Ready(RecentSuccess),
    Done,
}

impl Recent {
    fn accepts_selection(&self, uri: &ContentUri) -> bool {
        matches!(self, Self::Selecting(expected) if expected.as_ref().is_none_or(|target| target == uri))
    }

    fn complete(&mut self, ticket: Ticket, kind: RecentKind) {
        #[cfg(feature = "managed-document-editor")]
        if let Self::Indexed { ticket: opened, row, .. } = self {
            if *opened == ticket {
                row.accepted();
                *self = match ContentUri::parse(&row.uri) {
                    Some(uri) => Self::Ready(RecentSuccess { ticket, uri, display_name: Some(row.name.clone()), kind }),
                    None => Self::Done, // file: has no SAF repick identity
                };
            }
            return;
        }
        if !matches!(self, Self::Accepted { ticket: open, .. } if *open == ticket) { return; }
        if let Self::Accepted { ticket, uri } = std::mem::replace(self, Self::Done) {
            // The ordinary picker open carries no name. Do not query or reopen for one.
            *self = Self::Ready(RecentSuccess { ticket, uri, display_name: None, kind });
        }
    }

    #[cfg(feature = "external-pdf-page")]
    fn page_completed(&mut self, document: Ticket, outcome: pdf_page::Completion) {
        if outcome == pdf_page::Completion::Installed { self.complete(document, RecentKind::OriginalPdfPage); }
    }

    fn take(&mut self) -> Option<RecentSuccess> {
        if !matches!(self, Self::Ready(_)) { return None; }
        match std::mem::replace(self, Self::Done) { Self::Ready(success) => Some(success), _ => None }
    }
}

struct Live {
    #[cfg(feature = "managed-document-editor")]
    incoming: Option<resumed::Scope>,
    #[cfg(feature = "external-pdf-zoom")]
    zoom: zoom_route::ZoomRoute,
    recent: Recent,
    owner: PlatformOwner,
    phase: Phase,
    stop: Arc<Stop>,
    work: SyncSender<Work>,
    // Worker owns the slot. A failed wake/worker exit cannot strand an fd
    // in a live UI mailbox. No lock is held across dispatch, I/O, or wake.
    replies: Weak<Mutex<Option<Reply>>>,
}
impl Live {
    fn returns_home(&self) -> bool {
        #[cfg(feature = "managed-document-editor")]
        if self.incoming.is_some() { return false; }
        true
    }

    fn open_failure(&self, reason: &'static str) -> OpenFailure {
        if self.returns_home() { OpenFailure::returning_home(reason) } else { OpenFailure::new(reason) }
    }

    #[cfg(feature = "external-pdf-reader")]
    fn new_pdf_back(&self) -> Option<std::num::NonZeroU32> {
        if self.returns_home() { crate::platform_contract::new_back_owner() } else { None }
    }
}

impl Drop for Live {
    fn drop(&mut self) {
        self.stop.cancel();
        #[cfg(feature = "managed-document-editor")]
        if let Recent::Indexed { row, .. } = &self.recent { row.cancel(); }
        // Phase drops the original PickRequest. Dropping the mailboxes releases
        // the idle worker and any unread descriptor/preview; never join here.
    }
}

mod open_failure;
use open_failure::OpenFailure;

pub(crate) struct Flow(Result<Live, OpenFailure>);

// G's close-only handle remains owned after failure. Retry once here, never
// from Drop or another worker; a failed first close still retires this read.
#[cfg(feature = "external-pdf-reader")]
fn close_pdf<E>(mut close: impl FnMut() -> Result<(), E>) -> Result<(), E> {
    let first = close();
    if first.is_err() { let _ = close(); }
    first
}

fn host_error(error: saf::Error) -> HostError {
    match error {
        saf::Error::Cancelled => HostError::Cancelled,
        saf::Error::Denied => HostError::Denied,
        saf::Error::NotFound => HostError::NotFound,
        saf::Error::Io => HostError::Io,
        _ => HostError::Unavailable,
    }
}
fn message(error: HostError) -> &'static str {
    match error {
        HostError::Cancelled => "Document selection cancelled.",
        HostError::Denied => "Read access was denied.",
        HostError::NotFound => "The selected document was not found.",
        HostError::Io => "Could not read the selected document.",
        _ => UNAVAILABLE,
    }
}

fn semantic(input: impl std::io::Read, cancel: &mut dyn FnMut() -> bool) -> Result<Reader, &'static str> {
    document::read_external(input, cancel).map(Reader::from_picked)
        .map_err(|error| match error {
            OpenError::Parse(error) => error.message,
            OpenError::Io(_) => "Could not read the selected document.",
        })
}

// The only production caller receives Work::Parse after PlatformOwner has
// accepted the exact OpenRead ticket and URI. Transfer, never reopen, its File.
#[cfg(feature = "external-pdf-reader")]
fn parse(
    ticket: Ticket, resource: ReadResource, cancel: &mut dyn FnMut() -> bool,
    pdf: impl FnOnce(std::fs::File, Ticket) -> Reply,
) -> Reply {
    use accepted_input::{AcceptedInput, ProbeError};
    let result = match accepted_input::classify(resource.into_file(), cancel) {
        Ok(AcceptedInput::Pdf(file)) => return pdf(file, ticket),
        Ok(AcceptedInput::Semantic(input)) => semantic(input, cancel),
        Err(ProbeError::PdfNeedsCompleteSeekableFile) =>
            Err("PDF preview requires a complete, seekable file."),
        Err(ProbeError::Cancelled) => Err("Document open cancelled."),
        Err(ProbeError::Io(_)) => Err("Could not read the selected document."),
    };
    Reply::Parse(ticket, result)
}

fn worker(_slot: Slot, stop: Arc<Stop>, jobs: Receiver<Work>, out: Arc<Mutex<Option<Reply>>>, wake: ServiceWake,
    #[cfg(feature = "external-pdf-reader")] pdf: Option<Arc<PdfService>>,
    #[cfg(feature = "external-pdf-owned-input")] producer: Option<Arc<pdf_owned_input::Producer>>,
    #[cfg(feature = "managed-document-editor")] incoming: Option<Arc<resumed::Fence>>,
) {
    #[cfg(feature = "external-pdf-page")]
    let mut pages = pdf_jobs::PdfJobs::default();
    let current = || !stop.is_cancelled() && {
        #[cfg(feature = "managed-document-editor")]
        { incoming.as_ref().is_none_or(|fence| fence.current()) }
        #[cfg(not(feature = "managed-document-editor"))]
        { true }
    };
    let mut cancelled = || !current();
    while let Ok(job) = jobs.recv() {
        if cancelled() { break; }
        let reply = match job {
            #[cfg(feature = "managed-document-editor")]
            Work::Resumed(ticket, uri, permit, input) => {
                let result = permit.bind().ok_or(HostError::Cancelled).and_then(|credential| {
                    input.open(&credential, current)
                        .map(|file| Receipt::Opened(uri, ReadResource::from_read_only_file(file)))
                        .map_err(|error| match error.kind() {
                            std::io::ErrorKind::Interrupted => HostError::Cancelled,
                            std::io::ErrorKind::PermissionDenied => HostError::Denied,
                            std::io::ErrorKind::NotFound => HostError::NotFound,
                            _ => HostError::Io,
                        })
                });
                Reply::Open(HostReply { ticket, result })
            }
            #[cfg(feature = "external-pdf-zoom")]
            Work::Zoom(cmd) => pages.zoom(cmd, &stop),
            #[cfg(feature = "external-pdf-page")]
            Work::Render(req) => pages.render(req, &stop),
            #[cfg(feature = "external-pdf-page")]
            Work::Promote(p) => pages.promote(p, &stop),
            #[cfg(feature = "external-pdf-page")]
            Work::Discard(req) => pages.discard(req),
            #[cfg(feature = "managed-document-editor")]
            Work::Indexed(ticket, row) => {
                let result = row.open().map(|file| Receipt::OpenedIndexedRow(ReadResource::from_read_only_file(file)))
                    .map_err(|kind| match kind {
                        std::io::ErrorKind::Interrupted => HostError::Cancelled,
                        std::io::ErrorKind::PermissionDenied => HostError::Denied,
                        std::io::ErrorKind::NotFound => HostError::NotFound,
                        _ => HostError::Io,
                    });
                Reply::Open(HostReply { ticket, result })
            }
            Work::Await(ticket, waiter) => Reply::Pick(ticket, waiter.wait()),
            Work::Open(ticket, uri, selected) => {
                // Only this selection object can open its provider. URI text is
                // an identity check, never a path or a source of permission.
                let result = if selected.uri() == uri.as_str() {
                    selected.open_read().map(|file| Receipt::Opened(uri, ReadResource::from_read_only_file(file)))
                        .map_err(host_error)
                } else { Err(HostError::Unavailable) };
                Reply::Open(HostReply { ticket, result })
            }
            #[cfg(not(feature = "external-pdf-reader"))]
            Work::Parse(ticket, file) => Reply::Parse(ticket, semantic(file, &mut cancelled)),
            #[cfg(feature = "external-pdf-reader")]
            Work::Parse(ticket, file) => parse(ticket, file, &mut cancelled, |file, ticket| {
                #[cfg(all(feature = "external-pdf-reader", not(feature = "external-pdf-page")))]
                { Reply::Pdf(ticket, pdf_info::inspect(file, pdf.as_deref(), &stop)) }
                #[cfg(feature = "external-pdf-page")]
                { pages.open(file, ticket, pdf.as_ref(), &stop, #[cfg(feature = "external-pdf-owned-input")] producer.as_ref()) }
            }),
        };
        // One reply per admitted phase; the owner consumes it before issuing
        // another job. A queued wake is not proof of selection or successful I/O.
        if !publication::publish(&out, reply, current, || wake.wake().is_ok()) { break; }
    }
}

impl Flow {
    pub(crate) fn start(picker: &DocumentPicker, wake: &ServiceWake,
        #[cfg(feature = "external-pdf-reader")] pdf: Option<Arc<PdfService>>,
        #[cfg(feature = "external-pdf-owned-input")] producer: Option<Arc<pdf_owned_input::Producer>>,
        expected_recent_uri: Option<ContentUri>,
    ) -> Self {
        Self(Live::start(picker, wake, #[cfg(feature = "external-pdf-reader")] pdf, #[cfg(feature = "external-pdf-owned-input")] producer, expected_recent_uri).map_err(OpenFailure::returning_home))
    }

    pub(crate) fn take_recent_success(&mut self) -> Option<RecentSuccess> {
        self.0.as_mut().ok()?.recent.take()
    }

    pub(super) fn failure(&self) -> Option<&OpenFailure> { self.0.as_ref().err() }

    pub(super) fn shows_status(&self) -> bool {
        let Ok(live) = &self.0 else { return true };
        match live.phase {
            Phase::Picking(..) | Phase::Opening(_) | Phase::Parsing(_) => true,
            #[cfg(feature = "external-pdf-page")]
            Phase::Pdf(..) => live.replies.strong_count() == 0,
        }
    }

    pub(super) fn home_action(&self) -> Option<ActionId> {
        match self.0.as_ref().map(|live| &live.phase) {
            Ok(Phase::Picking(_, _, home)) => Some(*home),
            Ok(Phase::Opening(visit) | Phase::Parsing(visit)) => Some(visit.home),
            #[cfg(feature = "external-pdf-page")]
            Ok(Phase::Pdf(_, page)) => Some(page.home),
            Err(failure) => failure.home_action(),
        }
    }

    pub(super) fn accepts_home(&self, action: ActionId) -> bool {
        #[cfg(feature = "external-pdf-page")]
        if let Ok(Live { phase: Phase::Pdf(_, page), .. }) = &self.0 {
            return action == page.home && page.recovery_allows(action);
        }
        self.home_action() == Some(action)
    }

    pub(super) fn back_owner(&self) -> Option<std::num::NonZeroU32> {
        match &self.0 {
            Err(failure) => failure.back,
            #[cfg(feature = "external-pdf-page")]
            Ok(Live { phase: Phase::Pdf(_, page), .. }) => page.home_back,
            Ok(live) => live.phase.loading_back(),
        }
    }

    pub(crate) fn message(&self) -> &'static str {
        match &self.0 {
            Err(error) => error.message(),
            Ok(live) if live.replies.strong_count() == 0 => UNAVAILABLE,
            Ok(live) => match live.phase {
                Phase::Picking(..) => "Choose a document to read.",
                #[cfg(feature = "external-pdf-page")]
                Phase::Pdf(..) => "Loading PDF page…",
                Phase::Opening(_) => "Opening the selected document…",
                Phase::Parsing(_) => "Reading the selected document…",
            },
        }
    }

    pub(crate) fn ready(&mut self) -> Progress {
        let Ok(live) = &mut self.0 else { return Progress::None };
        #[cfg(feature = "managed-document-editor")]
        if live.incoming.as_ref().is_some_and(|scope| !scope.fence.current()) { return Progress::None; }
        let Some(slot) = live.replies.upgrade() else {
            self.0 = Err(live.open_failure(UNAVAILABLE));
            return Progress::Changed;
        };
        // A wake from an earlier route can race this worker's publication.
        // It will signal after unlocking, so never wait on the Activity thread.
        let reply = match slot.try_lock() {
            Ok(mut value) => value.take(),
            Err(TryLockError::WouldBlock) => return Progress::None,
            Err(TryLockError::Poisoned(e)) => e.into_inner().take(),
        };
        let Some(reply) = reply else { return Progress::None };
        #[cfg(feature = "managed-document-editor")]
        if live.incoming.as_ref().is_some_and(|scope| !scope.fence.current()) { return Progress::None; }
        match live.accept(reply) {
            Ok(progress) => progress,
            Err(error) => { self.0 = Err(live.open_failure(error)); Progress::Changed }
        }
    }
}

#[cfg(feature = "external-pdf-page")]
impl Flow {
    #[cfg(feature = "external-pdf-zoom")]
    pub(crate) fn attach_zoom(&mut self, gate: std::rc::Rc<zoom_mount::Gate>, wake: ServiceWake) {
        if let Ok(live) = &mut self.0 { live.zoom.attach(gate, wake); }
    }

    #[cfg(feature = "external-pdf-zoom")]
    pub(crate) fn zoom_geometry(&mut self, bounds: native_ui::IRect, scales: Option<(f32, f32)>) {
        if let Ok(live) = &mut self.0 { live.zoom.geometry(bounds, scales); }
    }

    #[cfg(feature = "external-pdf-zoom")]
    pub(crate) fn reflow_zoom_controls(&mut self, bounds: native_ui::IRect, scales: Option<(f32, f32)>) {
        self.zoom_geometry(bounds, scales);
        if let Ok(live) = &mut self.0 && let Phase::Pdf(_, page) = &live.phase {
            live.zoom.restore_checkpoint(page);
        }
    }

    #[cfg(feature = "external-pdf-zoom")]
    pub(crate) fn zoom_view<E>(&self, bounds: native_ui::IRect, density:f32, font:f32,
        draw:impl FnOnce(&native_ui::dsl::Node<'_>)->Result<(),E>,
    ) -> Option<Result<(),E>> {
        let live = self.0.as_ref().ok()?;
        if live.replies.strong_count() == 0 { return None; }
        let Phase::Pdf(_, page) = &live.phase else { return None };
        live.zoom.view(page,bounds,density,font,draw)
    }

    pub(crate) fn with_pdf<R, F: FnOnce(&native_ui::dsl::Node<'_>) -> R>(
        &self, bounds: native_ui::IRect, density: f32, font_scale: f32,
        submit: F,
    ) -> Result<R, F> {
        if let Ok(live) = &self.0 {
            if live.replies.strong_count() != 0 {
                if let Phase::Pdf(_, page) = &live.phase {
                    // Stock shape stays canonical even before a zoom host is attached;
                    // the caller still owns actual submission and any retirement barrier.
                    #[cfg(feature = "external-pdf-zoom")]
                    return Ok(page.with_node(bounds, density, font_scale,
                        |root| pdf_zoom::with_stable_fit_zoom_node(root, None, submit)));
                    #[cfg(not(feature = "external-pdf-zoom"))]
                    return Ok(page.with_node(bounds, density, font_scale, submit));
                }
            }
        }
        Err(submit)
    }

    /// A preview does not authorize input. Clear the previous failed-page offer
    /// before a mount attempt, including one skipped by the bitmap owner.
    pub(crate) fn begin_pdf_frame(&self) -> Option<impl Fn(&native_ui::dsl::Node<'_>) + '_> {
        let live = self.0.as_ref().ok()?;
        let Phase::Pdf(_, page) = &live.phase else { return None };
        if !page.is_failed() { return None; }
        page.clear_recovery_actions();
        // A disconnected worker can present a status screen with its own visible Back button.
        Some(move |root: &native_ui::dsl::Node<'_>| page.confirm_recovery_frame(root))
    }

    pub(crate) fn pdf_failure_visible(&self) -> bool {
        matches!(&self.0, Ok(live) if live.replies.strong_count() != 0
            && matches!(&live.phase, Phase::Pdf(_, page) if page.is_failed()))
    }

    fn demand(&mut self, change: impl FnOnce(&mut PdfPage) -> bool) -> bool {
        let Ok(live) = &mut self.0 else { return false };
        let Phase::Pdf(_, page) = &mut live.phase else { return false };
        if !change(page) { return false; }
        #[cfg(feature = "external-pdf-zoom")]
        {
            if let Err(reason) = live.zoom.pump(page, &live.work) {
                self.0 = Err(live.open_failure(reason)); return true;
            }
            if live.zoom.blocks_base() { return true; }
        }
        if let Some(request) = page.take_request() {
            if live.work.try_send(Work::Render(request)).is_err() { self.0 = Err(live.open_failure(UNAVAILABLE)); }
        }
        true
    }

    pub(crate) fn navigate(&mut self, action: native_ui::dsl::ActionId) -> bool {
        #[cfg(feature = "external-pdf-zoom")]
        if let Ok(live) = &mut self.0 && let Phase::Pdf(_, page) = &mut live.phase {
            if let Some(accepted) = live.zoom.activate(page,action) { return accepted; }
        }
        let changed = self.demand(|page| page.navigate_from_host(action));
        #[cfg(feature = "external-pdf-zoom")]
        if changed && let Ok(live) = &self.0 { live.zoom.retire_offer(); }
        changed
    }

    pub(crate) fn pdf_appearance_changes(&self, system_dark: Option<bool>) -> bool {
        matches!(&self.0, Ok(live) if matches!(&live.phase, Phase::Pdf(_, page)
            if page.appearance_changes(system_dark)))
    }

    // Font-only events must update the submitted slots, but never pump a
    // waiting worker just because the font changed on an otherwise identical Fit.
    pub(crate) fn reflow_pdf_font(&mut self, width: i32, height: i32, scales: (f32, f32)) -> bool {
        let mut visible = false;
        self.demand(|page| {
            visible = true;
            page.configure_viewport(width, height, scales.0, scales.1)
        });
        visible
    }

    pub(crate) fn viewport(&mut self, width: i32, height: i32, scales: (f32, f32),
        system_dark: Option<bool>,
    ) {
        self.demand(|page| { page.apply_system_dark(system_dark); page.configure_viewport(width, height, scales.0, scales.1); true });
    }

    pub(crate) fn ready_at(&mut self, width: i32, height: i32, scales: (f32, f32),
        system_dark: Option<bool>,
    ) -> Progress {
        // Invalidate a resized demand before preflight/commit. Dispatch the first
        // or replacement base only after the preceding worker reply has settled.
        let was_live = self.0.is_ok();
        self.viewport(width, height, scales, system_dark);
        let progress = self.ready();
        self.viewport(width, height, scales, system_dark);
        // Either dispatch can lose its worker before a reply. Present the failure
        // once even in a fit-only reader; there may not be another wake.
        let changed = was_live && self.0.is_err();
        #[cfg(feature = "external-pdf-zoom")]
        let changed = changed || self.0.as_ref().is_ok_and(|live| live.zoom.redraw());
        if changed && matches!(progress, Progress::None) {
            return Progress::Changed;
        }
        progress
    }
}

// Shared by genuine picker activation and an already admitted incoming flow.
// Slot is owned by the one worker until actual exit, never released by UI cancel.
fn start_worker(slot: Slot, wake: &ServiceWake,
    #[cfg(feature = "external-pdf-reader")] pdf: Option<Arc<PdfService>>,
    #[cfg(feature = "external-pdf-owned-input")] producer: Option<Arc<pdf_owned_input::Producer>>,
    #[cfg(feature = "managed-document-editor")] incoming: Option<Arc<resumed::Fence>>,
) -> Result<(Arc<Stop>, SyncSender<Work>, Weak<Mutex<Option<Reply>>>), &'static str> {
    let stop = Arc::new(Stop::default());
    let (work, jobs) = sync_channel(1);
    let out = Arc::new(Mutex::new(None));
    let replies = Arc::downgrade(&out);
    let flag = stop.clone();
    let signal = wake.clone();
    std::thread::Builder::new().name("alldoc-open".into())
        .spawn(move || worker(slot, flag, jobs, out, signal,
            #[cfg(feature = "external-pdf-reader")] pdf,
            #[cfg(feature = "external-pdf-owned-input")] producer,
            #[cfg(feature = "managed-document-editor")] incoming)).map_err(|_| UNAVAILABLE)?;
    Ok((stop, work, replies))
}

impl Live {
    fn start(picker: &DocumentPicker, wake: &ServiceWake,
        #[cfg(feature = "external-pdf-reader")] pdf: Option<Arc<PdfService>>,
        #[cfg(feature = "external-pdf-owned-input")] producer: Option<Arc<pdf_owned_input::Producer>>,
        expected_recent_uri: Option<ContentUri>,
    ) -> Result<Self, &'static str> {
        let mut owner = PlatformOwner::new().map_err(|_| UNAVAILABLE)?;
        let effect = owner.request(Command::PickDocument).map_err(|_| UNAVAILABLE)?;
        #[cfg(not(feature = "external-pdf-zoom"))]
        let slot = Slot::claim()?;
        #[cfg(feature = "external-pdf-zoom")]
        let (slot, interest) = Slot::claim(wake).ok_or(BUSY)?;
        let home = document_home_action()?;
        // Same original bounded worker; no picker is issued by its prologue.
        let (stop, work, replies) = start_worker(slot, wake,
            #[cfg(feature = "external-pdf-reader")] pdf,
            #[cfg(feature = "external-pdf-owned-input")] producer,
            #[cfg(feature = "managed-document-editor")] None)?;
        let Some((ticket, Command::PickDocument)) = owner.dispatch(effect) else { return Err(UNAVAILABLE) };
        let (request, waiter) = picker.open_document().map_err(|error| {
            let failure = host_error(error);
            let _ = owner.receive(HostReply { ticket, result: Err(failure) });
            if error == saf::Error::Busy { BUSY } else { message(failure) }
        })?;
        work.try_send(Work::Await(ticket, waiter)).map_err(|_| UNAVAILABLE)?;
        Ok(Self {
            #[cfg(feature = "external-pdf-zoom")]
            zoom: zoom_route::ZoomRoute::with_interest(interest),
            #[cfg(feature = "managed-document-editor")]
            incoming: None,
            recent: Recent::Selecting(expected_recent_uri), owner, phase: Phase::Picking(ticket, request, home), stop, work, replies })
    }

    fn accept(&mut self, reply: Reply) -> Result<Progress, &'static str> {
        match (&mut self.phase, reply) {
            (Phase::Picking(expected, request, _), Reply::Pick(ticket, completion)) if *expected == ticket => {
                let selected = match request.receive(completion) {
                    Ok(selected) => selected,
                    Err(error) => {
                        let failure = host_error(error);
                        // Only the originating picker's no-selection result is a normal return.
                        // A permission failure or a cancelled read after selection is still an error.
                        let settled = self.owner.receive(HostReply { ticket, result: Err(failure) });
                        if matches!(settled, Ok(Err(HostError::Cancelled))) {
                            return Ok(Progress::PickerCancelled);
                        }
                        return Err(if error == saf::Error::Busy { BUSY } else { message(failure) });
                    }
                };
                let uri = ContentUri::parse(selected.uri()).ok_or(UNAVAILABLE)?;
                let read = match selected.read_offer() {
                    ReadOffer::Temporary => OfferedRead::Temporary,
                    ReadOffer::MayPersist => OfferedRead::MayPersist,
                };
                let observed = Receipt::Selected(Selection { target: SafTarget::Document(uri), read });
                let Ok(Ok(Receipt::Selected(Selection { target: SafTarget::Document(uri), .. }))) =
                    self.owner.receive(HostReply { ticket, result: Ok(observed) }) else { return Err(UNAVAILABLE) };
                if !self.recent.accepts_selection(&uri) {
                    return Err("The selected document does not match this recent item.");
                }
                let effect = self.owner.request(Command::OpenRead(uri)).map_err(|_| UNAVAILABLE)?;
                let Some((ticket, Command::OpenRead(uri))) = self.owner.dispatch(effect) else { return Err(UNAVAILABLE) };
                self.phase = Phase::Opening(Loading::internal(ticket)?);
                self.work.try_send(Work::Open(ticket, uri, selected)).map_err(|_| UNAVAILABLE)?;
                Ok(Progress::Changed)
            }
            (Phase::Opening(visit), Reply::Open(reply)) if visit.ticket == reply.ticket => {
                let ticket = reply.ticket;
                let file = match self.owner.receive(reply).map_err(|_| UNAVAILABLE)?.map_err(message)? {
                    Receipt::Opened(uri, file) => { self.recent = Recent::Accepted { ticket, uri }; file }
                    #[cfg(feature = "managed-document-editor")]
                    Receipt::OpenedIndexedRow(file) if matches!(&self.recent,
                        Recent::Indexed { ticket: current, .. } if *current == ticket) => file,
                    _ => return Err(UNAVAILABLE),
                };
                self.phase = Phase::Parsing(*visit);
                self.work.try_send(Work::Parse(ticket, file)).map_err(|_| UNAVAILABLE)?;
                Ok(Progress::Changed)
            }
            #[cfg(feature = "external-pdf-page")]
            (Phase::Parsing(visit), Reply::PdfOpened(ticket, result)) if visit.ticket == ticket => {
                use crate::reader::RenderScope;
                use std::sync::atomic::AtomicU64;
                static NEXT_SCOPE: AtomicU64 = AtomicU64::new(1);
                let opened = result?;
                let document = NEXT_SCOPE.fetch_update(Ordering::Relaxed, Ordering::Relaxed, |n| n.checked_add(1))
                    .map_err(|_| UNAVAILABLE)?;
                let scope = RenderScope { document, lease: 1, generation: 0 };
                let mut page = PdfPage::new(ticket, scope, opened.count)?;
                // A newly admitted PDF is a new visit, not the indexed row's loading claim.
                page.home_back = self.new_pdf_back();
                page.set_document_appearance(opened.appearance);
                self.phase = Phase::Pdf(ticket, Box::new(page));
                Ok(Progress::Changed)
            }
            #[cfg(feature = "external-pdf-zoom")]
            (Phase::Pdf(_, page), Reply::Zoom(reply)) => {
                self.zoom.complete(page.zoom_source(),reply,&self.work).map(|changed|
                    if changed { Progress::Changed } else { Progress::None })
            }
            #[cfg(feature = "external-pdf-page")]
            (Phase::Pdf(document, _), Reply::PdfRetired(ticket, reason)) if *document == ticket =>
                Err(reason),
            #[cfg(feature = "external-pdf-page")]
            (Phase::Pdf(_, page), Reply::Rendered(request, result)) => {
                match result {
                    Ok(candidate) => {
                        let permit = (candidate.request() == request).then(|| page.preflight(candidate)).flatten();
                        let job = permit.map(Work::Promote).unwrap_or(Work::Discard(request));
                        self.work.try_send(job).map_err(|_| UNAVAILABLE)?;
                    }
                    Err(reason) => { page.finish_idle(Err((request, reason))); }
                }
                Ok(Progress::Changed)
            }
            #[cfg(feature = "external-pdf-page")]
            (Phase::Pdf(document, page), Reply::Promoted(request, result)) if *document == request.document => {
                self.recent.page_completed(*document, page.finish_idle(result.map_err(|reason| (request, reason))));
                Ok(Progress::Changed)
            }
            #[cfg(feature = "external-pdf-page")]
            (Phase::Pdf(_, page), Reply::Discarded(request)) => {
                page.finish_idle(Err((request, "The PDF page preview was discarded.")));
                Ok(Progress::Changed)
            }
            #[cfg(all(feature = "external-pdf-reader", not(feature = "external-pdf-page")))]
            (Phase::Parsing(visit), Reply::Pdf(ticket, result)) if visit.ticket == ticket =>
                result.map(|mut page| {
                    page.home_back = self.new_pdf_back();
                    Progress::Pdf(page)
                }),
            (Phase::Parsing(visit), Reply::Parse(ticket, result)) if visit.ticket == ticket => {
                let reader = result?;
                self.recent.complete(ticket, RecentKind::SemanticReader);
                Ok(Progress::Open(if self.returns_home() { reader.returning_home() } else { reader }))
            }
            // Includes any stale reader/error/file. Drop it without disturbing a
            // newer operation or guessing which route is currently visible.
            _ => Ok(Progress::None),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[cfg(feature = "external-pdf-page")]
    fn next_page(flow: &Flow) -> native_ui::dsl::ActionId {
        let Ok(Live { phase: Phase::Pdf(_, page), .. }) = &flow.0 else { panic!("expected PDF") };
        page.pager_actions()[1]
    }

    fn dispatched(owner: &mut PlatformOwner) -> Ticket {
        let uri = ContentUri::parse("content://test/document/id").unwrap();
        let effect = owner.request(Command::OpenRead(uri)).unwrap();
        owner.dispatch(effect).unwrap().0
    }

    #[test]
    fn late_parse_error_does_not_finish_the_replacement_route() {
        let mut retired = PlatformOwner::new().unwrap();
        let old = dispatched(&mut retired);
        let mut owner = PlatformOwner::new().unwrap();
        let current = dispatched(&mut owner);
        let mailbox = Arc::new(Mutex::new(None));
        let stop = Arc::new(Stop::default());
        let (work, jobs) = sync_channel(1);
        let mut flow = Flow(Ok(Live {
            #[cfg(feature = "external-pdf-zoom")]
            zoom: Default::default(),
            #[cfg(feature = "managed-document-editor")]
            incoming: None,
            recent: Recent::Done, owner, phase: Phase::Parsing(Loading::new(current, None).unwrap()), work, replies: Arc::downgrade(&mailbox),
            stop: stop.clone(),
        }));
        let publishing = mailbox.lock().unwrap();
        assert!(matches!(flow.ready(), Progress::None));
        drop(publishing);
        *mailbox.lock().unwrap() = Some(Reply::Parse(old, Err("old error")));
        assert!(matches!(flow.ready(), Progress::None));
        assert!(matches!(flow.0, Ok(Live { phase: Phase::Parsing(t), .. }) if t.ticket == current));
        *mailbox.lock().unwrap() = Some(Reply::Parse(current, Err("current error")));
        assert!(matches!(flow.ready(), Progress::Changed));
        assert_eq!(flow.message(), "current error");
        assert!(stop.is_cancelled());
        assert!(jobs.recv().is_err());
    }

    #[cfg(feature = "external-pdf-reader")]
    pub(super) fn check_visible_pdf_back(label: &str, mut install: impl FnMut(&mut crate::Shell)) {
        use crate::{Route, Shell};
        use native_ui::{app::{AppEvent, WindowMetrics}, dsl::{Content, Node}};
        use smallthingz_native_ui::alldoc::ReaderPalette;
        fn button(node: &Node<'_>, label: &str) -> Option<ActionId> {
            match node.content {
                Content::Button { label: title, action, enabled: true, .. } if title == label => Some(action),
                Content::Frame { children } => children.iter().find_map(|child| button(child, label)),
                _ => None,
            }
        }
        let shown = |shell: &Shell| shell.with_node(ReaderPalette::Inherit,
            |root| button(root, label)).flatten().expect("visible PDF Back");
        let mut shell = Shell::default();
        shell.update(AppEvent::Opened(WindowMetrics::new(640, 920)));
        install(&mut shell);
        let old = shown(&shell);
        assert!(!shell.reduce(AppEvent::Action(old), |_| panic!("Back opened a picker")).is_empty());
        assert!(matches!(shell.route, Route::Home(_)));
        install(&mut shell);
        assert!(shell.reduce(AppEvent::Action(old), |_| panic!("Back opened a picker")).is_empty(),
            "retired visible Back closed the next PDF");
        let current = shown(&shell);
        assert_ne!(current, old);
        assert!(!shell.reduce(AppEvent::Action(current), |_| panic!("Back opened a picker")).is_empty());
        assert!(matches!(shell.route, Route::Home(_)));
    }

    #[cfg(feature = "external-pdf-page")]
    #[test]
    fn raster_pdf_back_is_local_even_for_a_single_page() {
        use crate::reader::RenderScope;
        let mailbox = Arc::new(Mutex::new(None));
        let (work, _jobs) = sync_channel(1);
        check_visible_pdf_back("Back", |shell| {
            let mut owner = PlatformOwner::new().unwrap();
            let ticket = dispatched(&mut owner);
            let mut page = PdfPage::new(ticket, RenderScope { document: 1, lease: 1, generation: 0 }, 1).unwrap();
            page.set_viewport(640, 920, 1.0);
            shell.route = crate::Route::External(Flow(Ok(Live {
                #[cfg(feature = "external-pdf-zoom")]
                zoom: Default::default(),
                #[cfg(feature = "managed-document-editor")]
                incoming: None,
                owner, recent: Recent::Done, phase: Phase::Pdf(ticket, Box::new(page)),
                work: work.clone(), replies: Arc::downgrade(&mailbox), stop: Arc::default(),
            })));
        });
    }

    #[cfg(feature = "external-pdf-page")]
    #[test]
    fn only_current_pdf_open_dispatches_page_zero_on_the_same_wake() {
        use smallthingz_native_ui::alldoc::pdf::PageMetrics;
        use std::sync::mpsc::TryRecvError;

        let mut owner = PlatformOwner::new().unwrap();
        let current = dispatched(&mut owner);
        let stale = dispatched(&mut PlatformOwner::new().unwrap());
        // Bundled office-guide.pdf: three pages, each 600 x 800 points.
        let mailbox = Arc::new(Mutex::new(Some(Reply::PdfOpened(stale, Ok(OpenedPdf { count: 3, appearance: None })))));
        let (work, jobs) = sync_channel(1);
        let mut flow = Flow(Ok(Live {
            #[cfg(feature = "external-pdf-zoom")]
            zoom: Default::default(),
            #[cfg(feature = "managed-document-editor")]
            incoming: None,
            recent: Recent::Done, owner, phase: Phase::Parsing(Loading::new(current, None).unwrap()), work,
            replies: Arc::downgrade(&mailbox), stop: Arc::new(Stop::default()) }));

        assert!(matches!(flow.ready_at(1144, 1092, (2.0, 1.0), None), Progress::None));
        assert!(matches!(jobs.try_recv(), Err(TryRecvError::Empty)));
        assert!(flow.back_owner().is_none(), "an obsolete PDF reply must not claim Back");
        *mailbox.lock().unwrap() = Some(Reply::PdfOpened(current, Ok(OpenedPdf { count: 3, appearance: None })));
        assert!(matches!(flow.ready_at(1144, 1092, (2.0, 1.0), None), Progress::Changed));
        let Work::Render(r) = jobs.try_recv().unwrap() else { panic!("expected first render") };
        assert_eq!((r.document, r.page, r.ticket.page()), (current, 0, 0));
        assert_eq!(r.plan(PageMetrics::new(600, 800).unwrap()).unwrap().width, 450);
        let reader = flow.back_owner().expect("the internal PDF now owns Back");
        assert!(flow.navigate(next_page(&flow)));
        assert_eq!(flow.back_owner(), Some(reader), "paging must not replace the reader visit");

        assert!(matches!(flow.ready_at(1144, 1092, (2.0, 1.0), None), Progress::None));
        assert!(matches!(jobs.try_recv(), Err(TryRecvError::Empty)));
    }

    #[cfg(feature = "external-pdf-page")]
    #[test]
    fn failed_page_requires_visible_back_but_keeps_system_back_and_worker_loss_fallback() {
        use crate::{AppEvent, ReaderPalette, Route, Shell, WindowMetrics, reader::RenderScope};

        fn confirm_frame(shell: &Shell) {
            let Route::External(flow) = &shell.route else { panic!("expected PDF") };
            let confirm = flow.begin_pdf_frame().unwrap();
            shell.with_node(ReaderPalette::Inherit, confirm).unwrap();
        }
        enum Exit { Button, System, WorkerLost }
        for exit in [Exit::Button, Exit::System, Exit::WorkerLost] {
            let mut owner = PlatformOwner::new().unwrap();
            let ticket = dispatched(&mut owner);
            let mut page = PdfPage::new(ticket, RenderScope { document: 1, lease: 1, generation: 0 }, 2).unwrap();
            page.home_back = crate::platform_contract::new_back_owner();
            let (button, system) = (page.home, page.home_back.unwrap());
            let roomy = WindowMetrics::new(480, 720);
            page.set_viewport(480, 720, 1.0);
            let request = page.take_request().unwrap();
            page.finish_idle(Err((request, "Invalid PDF page.")));
            let mailbox = Arc::new(Mutex::new(None));
            let (work, _jobs) = sync_channel(1);
            let mut shell = Shell { metrics: roomy, route: Route::External(Flow(Ok(Live {
                #[cfg(feature = "external-pdf-zoom")]
                zoom: Default::default(),
                #[cfg(feature = "managed-document-editor")]
                incoming: None,
                recent: Recent::Done, owner, phase: Phase::Pdf(ticket, Box::new(page)),
                work, replies: Arc::downgrade(&mailbox), stop: Arc::default(),
            }))), ..Shell::default() };
            let press = |shell: &mut Shell| shell.reduce(AppEvent::Action(button), |_| unreachable!());
            assert!(press(&mut shell).is_empty(), "an unsubmitted error must not offer Back");
            confirm_frame(&shell);
            shell.reduce(AppEvent::Resized(WindowMetrics::new(60, 46)), |_| unreachable!());
            confirm_frame(&shell);
            assert!(press(&mut shell).is_empty(), "a delayed press on the hidden button must not leave the PDF");
            assert_eq!(shell.back_owner(), Some(system));
            match exit {
                Exit::System => assert!(!shell.commit_back(system).is_empty()),
                Exit::Button | Exit::WorkerLost => {
                    shell.reduce(AppEvent::Resized(roomy), |_| unreachable!());
                    if matches!(exit, Exit::WorkerLost) { drop(mailbox); }
                    assert!(press(&mut shell).is_empty(), "a resize alone is not a presentation");
                    confirm_frame(&shell);
                    assert!(!press(&mut shell).is_empty());
                }
            }
            assert!(matches!(shell.route, Route::Home(_)));
        }
    }

    #[cfg(feature = "external-pdf-page")]
    #[test]
    fn retired_retry_does_not_wake_other_page_demand() {
        use crate::reader::RenderScope;
        use native_ui::dsl::{ActionId, Content, Node};
        use std::sync::mpsc::TryRecvError;
        fn retry_button(node: &Node<'_>) -> Option<ActionId> {
            if node.bounds.left >= node.bounds.right || node.bounds.top >= node.bounds.bottom { return None; }
            match node.content {
                Content::Frame { children } | Content::PassThroughFrame { children } =>
                    children.iter().find_map(retry_button),
                _ if node.content.button_caption() == Some("Retry page 1") =>
                    node.content.button_action().and_then(|(id, on)| on.then_some(id)),
                _ => None,
            }
        }
        fn mount(flow: &Flow, bounds: native_ui::IRect) -> Option<ActionId> {
            let confirm = flow.begin_pdf_frame()?;
            flow.with_pdf(bounds, 2.0, 1.0, |root| {
                confirm(root);
                retry_button(root)
            }).ok().flatten()
        }
        let mut owner = PlatformOwner::new().unwrap();
        let ticket = dispatched(&mut owner);
        let mut page = PdfPage::new(ticket, RenderScope { document: 1, lease: 1, generation: 0 }, 2).unwrap();
        page.set_viewport(1144, 1092, 2.0);
        let a = page.take_request().unwrap();
        page.finish_idle(Err((a, "A failed.")));
        let bounds = native_ui::IRect::new(0, 0, 1144, 1092);
        let old = page.with_node(bounds, 2.0, 1.0, retry_button).unwrap();
        let mailbox = Arc::new(Mutex::new(None));
        let (work, jobs) = sync_channel(1);
        let mut flow = Flow(Ok(Live {
            #[cfg(feature = "external-pdf-zoom")]
            zoom: Default::default(),
            #[cfg(feature = "managed-document-editor")]
            incoming: None,
            recent: Recent::Done, owner, phase: Phase::Pdf(ticket, Box::new(page)),
            work, replies: Arc::downgrade(&mailbox), stop: Arc::default() }));
        assert!(!flow.navigate(old), "a preview must not dispatch worker work");
        assert_eq!(mount(&flow, bounds), Some(old));
        let next = next_page(&flow);
        let tiny = native_ui::IRect::new(0, 0, 128, 96);
        flow.viewport(128, 96, (2.0, 1.0), None);
        assert_eq!(mount(&flow, tiny), None);
        assert!(!flow.navigate(old));
        assert!(!flow.navigate(next));
        assert!(matches!(jobs.try_recv(), Err(TryRecvError::Empty)));
        flow.viewport(1144, 1092, (2.0, 1.0), None);
        assert!(flow.begin_pdf_frame().is_some());
        assert!(!flow.navigate(old), "a skipped frame must not authorize Retry");
        assert_eq!(mount(&flow, bounds), Some(old));
        assert!(flow.navigate(old));
        let Work::Render(b) = jobs.try_recv().unwrap() else { panic!("expected render") };
        *mailbox.lock().unwrap() = Some(Reply::Rendered(b, Err("B failed.")));
        assert!(matches!(flow.ready(), Progress::Changed));
        let current = flow.with_pdf(bounds, 2.0, 1.0, retry_button).ok().flatten().unwrap();
        assert_ne!(old, current);
        assert!(!flow.navigate(current), "a new failure needs its own successful frame");
        assert_eq!(mount(&flow, bounds), Some(current));
        assert!(!flow.navigate(old));
        assert!(matches!(jobs.try_recv(), Err(TryRecvError::Empty)));
        assert!(flow.navigate(current));
        assert!(!flow.navigate(current));
        let Work::Render(c) = jobs.try_recv().unwrap() else { panic!("expected one render") };
        assert_ne!(c.ticket, b.ticket);
        assert_eq!(c.document, ticket);
        // Navigate while C owns the slot; its terminal reply makes page 2
        // eligible, without yet pumping the next viewport request.
        assert!(flow.navigate(next_page(&flow)));
        *mailbox.lock().unwrap() = Some(Reply::Rendered(c, Err("Obsolete.")));
        assert!(matches!(flow.ready(), Progress::Changed));
        assert!(!flow.navigate(current));
        assert!(!flow.navigate(old));
        assert!(matches!(jobs.try_recv(), Err(TryRecvError::Empty)));
        flow.viewport(1144, 1092, (2.0, 1.0), None);
        assert!(matches!(jobs.try_recv(), Ok(Work::Render(r)) if r.page == 1 && r.document == ticket));
        assert!(matches!(jobs.try_recv(), Err(TryRecvError::Empty)));
    }

    #[cfg(feature = "external-pdf-owned-input")]
    #[test]
    fn saved_defaults_arrive_only_with_the_current_open_and_never_from_a_late_reply() {
        use crate::appearance::{DocumentAppearance, ReadingMode};
        use std::sync::mpsc::TryRecvError;
        let mut owner = PlatformOwner::new().unwrap();
        let current = dispatched(&mut owner);
        let stale = dispatched(&mut PlatformOwner::new().unwrap());
        let mailbox = Arc::new(Mutex::new(None));
        let (work, jobs) = sync_channel(1);
        let mut flow = Flow(Ok(Live {
            #[cfg(feature = "external-pdf-zoom")]
            zoom: Default::default(),
            #[cfg(feature = "managed-document-editor")]
            incoming: None,
            recent: Recent::Done, owner, phase: Phase::Parsing(Loading::new(current, None).unwrap()), work,
            replies: Arc::downgrade(&mailbox), stop: Arc::default(),
        }));
        let saved_dark = DocumentAppearance { mode: ReadingMode::Dark, ..Default::default() };
        let saved_light = DocumentAppearance { mode: ReadingMode::Light, ..Default::default() };
        let opened = |appearance| OpenedPdf { count: 3, appearance: Some(appearance) };
        *mailbox.lock().unwrap() = Some(Reply::PdfOpened(stale, Ok(opened(saved_light))));
        assert!(matches!(flow.ready_at(480, 960, (1.0, 1.0), Some(false)), Progress::None));
        assert!(matches!(jobs.try_recv(), Err(TryRecvError::Empty)));
        *mailbox.lock().unwrap() = Some(Reply::PdfOpened(current, Ok(opened(saved_dark))));
        assert!(matches!(flow.ready_at(480, 960, (1.0, 1.0), Some(false)), Progress::Changed));
        let Work::Render(b) = jobs.try_recv().unwrap() else { panic!("current saved appearance render") };
        assert_eq!(b.appearance, smallthingz_native_ui::alldoc::pdf::PdfPaperInk::new([0; 3], [238; 3], 0));
        assert!(!flow.pdf_appearance_changes(Some(true))); // explicit Dark ignores system toggles
        *mailbox.lock().unwrap() = Some(Reply::PdfOpened(stale, Err("late A open failure")));
        assert!(matches!(flow.ready_at(480, 960, (1.0, 1.0), Some(false)), Progress::None));
        *mailbox.lock().unwrap() = Some(Reply::PdfOpened(current, Ok(opened(saved_light))));
        assert!(matches!(flow.ready_at(480, 960, (1.0, 1.0), Some(false)), Progress::None));
        assert!(matches!(jobs.try_recv(), Err(TryRecvError::Empty)));
    }

    #[cfg(feature = "external-pdf-owned-input")]
    #[test]
    fn same_geometry_shell_night_change_cancels_old_request_before_ready() {
        use std::sync::mpsc::TryRecvError;
        use crate::{Shell, Route, reader::RenderScope};
        use native_ui::app::{AppEvent, WindowConfiguration, WindowMetrics};
        let mut owner = PlatformOwner::new().unwrap();
        let ticket = dispatched(&mut owner);
        let mailbox = Arc::new(Mutex::new(None));
        let (work, jobs) = sync_channel(1);
        let mut page = PdfPage::new(ticket, RenderScope { document: 1, lease: 1, generation: 0 }, 2).unwrap();
        page.set_document_appearance(Some(crate::appearance::DocumentAppearance::default()));
        let flow = Flow(Ok(Live {
            #[cfg(feature = "external-pdf-zoom")]
            zoom: Default::default(),
            #[cfg(feature = "managed-document-editor")]
            incoming: None,
            recent: Recent::Done, owner, phase: Phase::Pdf(ticket, Box::new(page)),
            work, replies: Arc::downgrade(&mailbox), stop: Arc::default(),
        }));
        let light = WindowConfiguration::new(2.0, 1.0, Some(false)).unwrap();
        let dark = WindowConfiguration::new(2.0, 1.0, Some(true)).unwrap();
        let mut shell = Shell { route: Route::External(flow), metrics: WindowMetrics::new(1144, 1092),
            configuration: Some(light), ..Shell::default() };
        shell.pdf_viewport(shell.metrics);
        let Work::Render(a) = jobs.try_recv().unwrap() else { panic!("light render") };
        assert_eq!(a.appearance, smallthingz_native_ui::alldoc::pdf::PdfPaperInk::new([255; 3], [32; 3], 0));
        assert!(!shell.update(AppEvent::WindowConfiguration(Some(dark))).is_empty());
        assert!(matches!(jobs.try_recv(), Err(TryRecvError::Empty)));
        *mailbox.lock().unwrap() = Some(Reply::Rendered(a, Err("late light failure")));
        shell.ready();
        let Work::Render(b) = jobs.try_recv().unwrap() else { panic!("dark replacement") };
        assert_eq!(b.appearance, smallthingz_native_ui::alldoc::pdf::PdfPaperInk::new([0; 3], [238; 3], 0));
        assert_ne!(a.ticket, b.ticket);
        *mailbox.lock().unwrap() = Some(Reply::Rendered(a, Err("duplicate A error")));
        shell.ready();
        assert!(matches!(jobs.try_recv(), Err(TryRecvError::Empty)));
        shell.update(AppEvent::Closed);
        assert!(jobs.recv().is_err());
    }

    #[cfg(feature = "external-pdf-page")]
    #[test]
    fn terminal_renderer_failure_retires_the_document_not_just_a_page() {
        use crate::reader::RenderScope;
        let mut owner = PlatformOwner::new().unwrap();
        let current = dispatched(&mut owner);
        let stale = dispatched(&mut PlatformOwner::new().unwrap());
        let mailbox = Arc::new(Mutex::new(None));
        let stop = Arc::new(Stop::default());
        let (work, jobs) = sync_channel(1);
        let mut page = PdfPage::new(current, RenderScope { document: 1, lease: 1, generation: 0 }, 3).unwrap();
        page.set_viewport(480, 960, 1.0);
        let _pending = page.take_request().unwrap();
        assert!(page.navigate(page.pager_actions()[1]));
        let mut flow = Flow(Ok(Live {
            #[cfg(feature = "external-pdf-zoom")]
            zoom: Default::default(),
            #[cfg(feature = "managed-document-editor")]
            incoming: None,
            recent: Recent::Done, owner, phase: Phase::Pdf(current, Box::new(page)), stop: stop.clone(),
            work, replies: Arc::downgrade(&mailbox) }));
        *mailbox.lock().unwrap() = Some(Reply::PdfRetired(stale, "stale"));
        assert!(matches!(flow.ready(), Progress::None));
        *mailbox.lock().unwrap() = Some(Reply::PdfRetired(current, "close failed"));
        assert!(matches!(flow.ready_at(480, 960, (1.0, 1.0), None), Progress::Changed));
        assert_eq!(flow.message(), "close failed");
        assert!(stop.is_cancelled());
        assert!(jobs.recv().is_err());
    }

    #[cfg(feature = "external-pdf-page")]
    #[test]
    fn worker_loss_on_fit_dispatch_presents_the_failure_once() {
        use crate::reader::RenderScope;
        let mut owner = PlatformOwner::new().unwrap();
        let ticket = dispatched(&mut owner);
        let mut page = PdfPage::new(ticket, RenderScope { document: 1, lease: 1, generation: 0 }, 2).unwrap();
        page.home_back = crate::platform_contract::new_back_owner();
        let reader_back = page.home_back.unwrap();
        let stop = Arc::new(Stop::default());
        let (work, jobs) = sync_channel(1);
        drop(jobs); // worker exited before the first nonempty fit viewport
        let mut flow = Flow(Ok(Live {
            #[cfg(feature = "external-pdf-zoom")]
            zoom: Default::default(),
            #[cfg(feature = "managed-document-editor")]
            incoming: None,
            recent: Recent::Done, owner, phase: Phase::Pdf(ticket, Box::new(page)),
            stop: stop.clone(), work, replies: Weak::new(),
        }));
        assert!(matches!(flow.ready_at(480, 960, (1.0, 1.0), None), Progress::Changed),
            "a lost PDF renderer must replace the loading frame");
        assert_eq!(flow.failure().unwrap().message(), UNAVAILABLE);
        let failure_back = flow.back_owner().expect("internal failure returns to Home");
        assert_ne!(failure_back, reader_back);
        assert!(stop.is_cancelled());
        assert!(matches!(flow.ready_at(480, 960, (1.0, 1.0), None), Progress::None));
        assert_eq!(flow.back_owner(), Some(failure_back));
    }

    #[cfg(feature = "external-pdf-reader")]
    #[test]
    fn accepted_semantic_pipe_still_decodes_but_pdf_pipe_never_enters_renderer() {
        use std::{fs::File, io::Write, os::fd::OwnedFd};
        let ticket = dispatched(&mut PlatformOwner::new().unwrap());
        let parse_pipe = |bytes: &[u8]| {
            let (r, mut w) = std::io::pipe().unwrap();
            w.write_all(bytes).unwrap();
            drop(w);
            let file = ReadResource::from_read_only_file(File::from(OwnedFd::from(r)));
            parse(ticket, file, &mut || false, |_, _| panic!("pipe offered to PDF renderer"))
        };
        assert!(matches!(parse_pipe(br"{\rtf1 Original text}"), Reply::Parse(t, Ok(_)) if t == ticket));
        assert!(matches!(parse_pipe(b"%PDF-1.7"), Reply::Parse(t, Err("PDF preview requires a complete, seekable file.")) if t == ticket));
    }

    #[test]
    fn only_matching_open_hands_the_same_descriptor_to_parse_and_records_success_once() {
        use std::{fs::File, io::Write, os::fd::{AsRawFd, OwnedFd}};
        let uri = ContentUri::parse("content://test/document/id").unwrap();
        let mut owner = PlatformOwner::new().unwrap();
        let ticket = dispatched(&mut owner);
        let stale = dispatched(&mut PlatformOwner::new().unwrap());
        let (work, jobs) = sync_channel(1);
        let mut live = Live {
            #[cfg(feature = "external-pdf-zoom")]
            zoom: Default::default(),
            #[cfg(feature = "managed-document-editor")]
            incoming: None,
            recent: Recent::Done, phase: Phase::Opening(Loading::internal(ticket).unwrap()), owner, work, replies: Weak::new(),
            stop: Arc::new(Stop::default()),
        };
        let opened = |t| {
            let (r, mut writer) = std::io::pipe().unwrap();
            writer.write_all(br"{\rtf1 Real provider text}").unwrap();
            drop(writer);
            let fd = r.as_raw_fd();
            let file = ReadResource::from_read_only_file(File::from(OwnedFd::from(r)));
            (fd, Reply::Open(HostReply { ticket: t, result: Ok(Receipt::Opened(uri.clone(), file)) }))
        };
        let loading = live.phase.loading_back().expect("Back cancels the internal open");
        assert!(matches!(live.accept(opened(stale).1), Ok(Progress::None)));
        assert!(jobs.try_recv().is_err());
        let (fd, reply) = opened(ticket);
        assert!(matches!(live.accept(reply), Ok(Progress::Changed)));
        assert_eq!(live.phase.loading_back(), Some(loading), "a provider reply is not a new visit");
        let Work::Parse(t, resource) = jobs.try_recv().unwrap() else { panic!("expected parse") };
        assert_eq!(t, ticket);
        let file = resource.into_file();
        assert_eq!(file.as_raw_fd(), fd);
        assert!(live.recent.take().is_none()); // Opened, not yet read.
        assert!(matches!(live.accept(Reply::Parse(stale, Err("late"))), Ok(Progress::None)));
        let parsed = semantic(file, &mut || false);
        let Ok(Progress::Open(reader)) = live.accept(Reply::Parse(t, parsed)) else {
            panic!("the selected document should open");
        };
        let reading = reader.home_back.expect("internal reader owns Back");
        assert_ne!(reading.0, loading, "a queued loading Back cannot leave the new reader");
        let success = live.recent.take().unwrap();
        assert_eq!(success.ticket, ticket);
        assert_eq!(success.uri.as_str(), uri.as_str());
        assert!(success.display_name.is_none());
        assert_eq!(success.kind, RecentKind::SemanticReader);
        assert!(live.recent.take().is_none());
    }

    #[test]
    fn unread_open_fd_drops_when_worker_mailbox_retires() {
        use std::{fs::{self, File}, os::fd::{AsRawFd, OwnedFd}};
        // Observe the real read endpoint, not a fabricated Android selection.
        let (reader, _writer) = std::io::pipe().unwrap();
        let link = format!("/proc/self/fd/{}", reader.as_raw_fd());
        let pipe = fs::read_link(&link).unwrap();
        let uri = ContentUri::parse("content://test/document/id").unwrap();
        let mut owner = PlatformOwner::new().unwrap();
        let ticket = dispatched(&mut owner);
        let file = ReadResource::from_read_only_file(File::from(OwnedFd::from(reader)));
        let out = Arc::new(Mutex::new(Some(Reply::Open(HostReply {
            ticket, result: Ok(Receipt::Opened(uri, file)),
        }))));
        let route = Arc::downgrade(&out);
        drop(out); // Same last strong reference dropped by worker on fatal wake.
        assert!(route.upgrade().is_none());
        match fs::read_link(link) {
            Ok(reused) => assert_ne!(reused, pipe),
            Err(error) => assert_eq!(error.kind(), std::io::ErrorKind::NotFound),
        }
    }
    #[test]
    fn repick_matches_the_encoded_uri_exactly() {
        let parse = |s: &str| ContentUri::parse(s).unwrap();
        let exact = "content://test/document/folder%2Fitem";
        let gate = Recent::Selecting(Some(parse(exact)));
        assert!(!gate.accepts_selection(&parse("content://test/document/folder/item")));
        assert!(!gate.accepts_selection(&parse("content://test/document/folder%2fitem")));
        assert!(gate.accepts_selection(&parse(exact)));
        assert!(Recent::Selecting(None).accepts_selection(&parse(exact)));
    }

    #[test]
    fn recent_success_belongs_to_the_first_current_completion_only() {
        use RecentKind::{OriginalPdfPage, SemanticReader};
        let stale = dispatched(&mut PlatformOwner::new().unwrap());
        let uri = ContentUri::parse("content://test/document/folder%2Fitem").unwrap();
        for (first, duplicate) in [(SemanticReader, OriginalPdfPage), (OriginalPdfPage, SemanticReader)] {
            let ticket = dispatched(&mut PlatformOwner::new().unwrap());
            let mut gate = Recent::Accepted {
                ticket, uri: uri.clone(),
            };
            gate.complete(stale, SemanticReader);
            assert!(gate.take().is_none());
            gate.complete(ticket, first);
            gate.complete(ticket, duplicate);
            let success = gate.take().unwrap();
            assert_eq!(success.ticket, ticket);
            assert_eq!(success.uri.as_str(), uri.as_str());
            assert!(success.display_name.is_none());
            assert_eq!(success.kind, first);
            assert!(gate.take().is_none());
            gate.complete(ticket, OriginalPdfPage); // another page, same document ticket
            assert!(gate.take().is_none());
        }
    }

    #[cfg(feature = "external-pdf-page")]
    #[test]
    fn only_installed_page_of_the_accepted_document_completes_a_recent() {
        use pdf_page::Completion::{Failed, Installed, Stale};
        let ticket = dispatched(&mut PlatformOwner::new().unwrap());
        let old = dispatched(&mut PlatformOwner::new().unwrap());
        let uri = ContentUri::parse("content://test/document/page").unwrap();
        let mut gate = Recent::Accepted { ticket, uri };
        gate.page_completed(ticket, Failed);
        gate.page_completed(ticket, Stale);
        gate.page_completed(old, Installed);
        assert!(gate.take().is_none());
        gate.page_completed(ticket, Installed);
        assert_eq!(gate.take().unwrap().kind, RecentKind::OriginalPdfPage);
        gate.page_completed(ticket, Installed);
        assert!(gate.take().is_none());
    }

    #[cfg(feature = "external-pdf-zoom")]
    #[test]
    fn late_stock_pager_cannot_change_demand_before_fit_is_restored() {
        use crate::reader::RenderScope;
        use native_ui::dsl::Content;
        use std::sync::mpsc::TryRecvError;

        let mut owner = PlatformOwner::new().unwrap();
        let document = dispatched(&mut owner);
        let mut page = PdfPage::new(document, RenderScope { document: 1, lease: 1, generation: 0 }, 3).unwrap();
        assert!(page.navigate(page.pager_actions()[1])); // Middle page: both stock buttons are enabled.
        let mailbox = Arc::new(Mutex::new(None));
        let (work, jobs) = sync_channel(1);
        let mut flow = Flow(Ok(Live { zoom: Default::default(),
            #[cfg(feature = "managed-document-editor")]
            incoming: None,
            recent: Recent::Done, owner,
            phase: Phase::Pdf(document, Box::new(page)), work, replies: Arc::downgrade(&mailbox),
            stop: Arc::default() }));

        flow.viewport(1144, 1092, (2.0, 1.0), None);
        let Work::Render(base) = jobs.try_recv().unwrap() else { panic!("expected base render") };
        assert_eq!((base.document, base.page), (document, 1));
        let bounds = native_ui::IRect::new(0, 0, 1144, 1092);
        let [prev, next] = flow.with_pdf(bounds, 2.0, 1.0, |root| {
            let Content::Frame { children } = &root.content else { panic!("expected stock PDF frame") };
            ["Previous", "Next"].map(|name| children.iter().find_map(|n| match n.content {
                Content::Button { label, enabled: true, action, .. } if label == name => Some(action),
                _ => None,
            }).unwrap())
        }).ok().unwrap();
        let zoom = &flow.0.as_ref().ok().unwrap().zoom;
        zoom.await_fit_submit();
        assert!(!zoom.blocks_base()); // No visit, flight or credit to mask a missing input guard.
        assert!(!flow.navigate(next));
        assert!(matches!(jobs.try_recv(), Err(TryRecvError::Empty)));
        // A mutated target can stay hidden while a base request is pending.
        // Settle that request through Ready without inventing bitmap pixels.
        *mailbox.lock().unwrap() = Some(Reply::Rendered(base, Err("Page unavailable.")));
        assert!(matches!(flow.ready_at(1144, 1092, (2.0, 1.0), None), Progress::Changed));
        assert!(matches!(jobs.try_recv(), Err(TryRecvError::Empty)));
        assert!(!flow.navigate(prev)); // A worker reply is not a stock-frame acknowledgement.
        assert!(matches!(flow.ready_at(1144, 1092, (2.0, 1.0), None), Progress::None));
        assert!(matches!(jobs.try_recv(), Err(TryRecvError::Empty)));

        // Acknowledging Fit, unlike draining the mailbox, restores the stock pager.
        flow.0.as_ref().ok().unwrap().zoom.confirm_fit_submit();
        assert!(flow.navigate(prev));
        assert!(matches!(jobs.try_recv(), Ok(Work::Render(r)) if (r.document, r.page) == (document, 0)));
        assert!(matches!(jobs.try_recv(), Err(TryRecvError::Empty)));
    }

}
