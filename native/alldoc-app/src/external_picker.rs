//! One foreground Open command. Each route owns its mailbox, request guard and
//! tickets; workers never look up a current Activity, route, URI, or selection.
use crate::{
    document::{self, OpenError},
    platform_contract::{Command, ContentUri, HostError, HostReply, OfferedRead, PlatformOwner,
        ReadResource, Receipt, SafTarget, Selection, Ticket},
    reading_scene::Reader,
};
use native_ui::android::ServiceWake;
use smallthingz_native_ui::saf::{
    self, DocumentPicker, PickCompletion, PickRequest, PickWaiter, ReadOffer, SelectedDocument,
};
use std::sync::{
    Arc, Mutex, TryLockError, Weak,
    atomic::{AtomicBool, AtomicUsize, Ordering},
    mpsc::{Receiver, SyncSender, sync_channel},
};

const UNAVAILABLE: &str = "Document access is unavailable.";
const BUSY: &str = "Document access is busy. Go back to try again.";

// A remote provider may never return from open/read. Back must not join it,
// and repeatedly reopening must not create unbounded blocked native threads.
// This is only a resource count; no Activity, callback or result is shared.
static WORKERS: AtomicUsize = AtomicUsize::new(0);
struct Slot;
impl Slot {
    fn claim() -> Result<Self, &'static str> {
        WORKERS.fetch_update(Ordering::Relaxed, Ordering::Relaxed, |n| (n < 2).then(|| n + 1))
            .map(|_| Self).map_err(|_| BUSY)
    }
}
impl Drop for Slot {
    fn drop(&mut self) { WORKERS.fetch_sub(1, Ordering::Relaxed); }
}

enum Work {
    Await(Ticket, PickWaiter),
    Open(Ticket, ContentUri, SelectedDocument),
    Parse(Ticket, ReadResource),
}
enum Reply {
    Pick(Ticket, PickCompletion),
    Open(HostReply),
    Parse(Ticket, Result<Reader, &'static str>),
}
enum Phase {
    Picking(Ticket, PickRequest),
    Opening(Ticket),
    Parsing(Ticket),
}
pub(crate) enum Progress { None, Changed, Open(Reader) }

struct Live {
    owner: PlatformOwner,
    phase: Phase,
    stop: Arc<AtomicBool>,
    work: SyncSender<Work>,
    // Worker owns the slot. A failed wake/worker exit cannot strand an fd
    // in a live UI mailbox. No lock is held across dispatch, I/O, or wake.
    replies: Weak<Mutex<Option<Reply>>>,
}
impl Drop for Live {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Release);
        // Phase drops the original PickRequest. Dropping the mailboxes releases
        // the idle worker and any unread descriptor/preview; never join here.
    }
}

pub(crate) struct Flow(Result<Live, &'static str>);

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

fn worker(_slot: Slot, stop: Arc<AtomicBool>, jobs: Receiver<Work>, out: Arc<Mutex<Option<Reply>>>, wake: ServiceWake) {
    let mut cancelled = || stop.load(Ordering::Acquire);
    while let Ok(job) = jobs.recv() {
        if cancelled() { break; }
        let reply = match job {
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
            Work::Parse(ticket, file) => Reply::Parse(ticket, document::read_external(file, &mut cancelled)
                .map(Reader::from_external)
                .map_err(|error| match error {
                    OpenError::Parse(error) => error.message,
                    OpenError::Io(_) => "Could not read the selected document.",
                })),
        };
        // One reply per admitted phase; the owner consumes it before issuing
        // another job. A queued wake is not proof of selection or successful I/O.
        if cancelled() { break; }
        {
            let mut slot = out.lock().unwrap_or_else(|e| e.into_inner());
            if slot.is_some() { break; }
            *slot = Some(reply);
        }
        if wake.wake().is_err() { break; }
    }
}

impl Flow {
    pub(crate) fn start(picker: &DocumentPicker, wake: &ServiceWake) -> Self {
        Self(Live::start(picker, wake))
    }

    pub(crate) fn message(&self) -> &'static str {
        match &self.0 {
            Err(error) => error,
            Ok(live) if live.replies.strong_count() == 0 => UNAVAILABLE,
            Ok(live) => match live.phase {
                Phase::Picking(..) => "Choose a document to read.",
                Phase::Opening(_) => "Opening the selected document…",
                Phase::Parsing(_) => "Reading the selected document…",
            },
        }
    }

    pub(crate) fn ready(&mut self) -> Progress {
        let Ok(live) = &mut self.0 else { return Progress::None };
        let Some(slot) = live.replies.upgrade() else {
            self.0 = Err(UNAVAILABLE);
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
        match live.accept(reply) {
            Ok(progress) => progress,
            Err(error) => { self.0 = Err(error); Progress::Changed }
        }
    }
}

impl Live {
    fn start(picker: &DocumentPicker, wake: &ServiceWake) -> Result<Self, &'static str> {
        let mut owner = PlatformOwner::new().map_err(|_| UNAVAILABLE)?;
        let effect = owner.request(Command::PickDocument).map_err(|_| UNAVAILABLE)?;
        let slot = Slot::claim()?;
        let stop = Arc::new(AtomicBool::new(false));
        let (work, jobs) = sync_channel(1);
        let out = Arc::new(Mutex::new(None));
        let replies = Arc::downgrade(&out);
        let flag = stop.clone();
        let signal = wake.clone();
        // Fail before issuing OS UI if no thread is available.
        std::thread::Builder::new().name("alldoc-open".into())
            .spawn(move || worker(slot, flag, jobs, out, signal)).map_err(|_| UNAVAILABLE)?;
        let Some((ticket, Command::PickDocument)) = owner.dispatch(effect) else { return Err(UNAVAILABLE) };
        let (request, waiter) = picker.open_document().map_err(|error| {
            let failure = host_error(error);
            let _ = owner.receive(HostReply { ticket, result: Err(failure) });
            if error == saf::Error::Busy { BUSY } else { message(failure) }
        })?;
        work.try_send(Work::Await(ticket, waiter)).map_err(|_| UNAVAILABLE)?;
        Ok(Self { owner, phase: Phase::Picking(ticket, request), stop, work, replies })
    }

    fn accept(&mut self, reply: Reply) -> Result<Progress, &'static str> {
        match (&self.phase, reply) {
            (Phase::Picking(expected, request), Reply::Pick(ticket, completion)) if *expected == ticket => {
                let selected = match request.receive(completion) {
                    Ok(selected) => selected,
                    Err(error) => {
                        let failure = host_error(error);
                        let _ = self.owner.receive(HostReply { ticket, result: Err(failure) });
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
                let effect = self.owner.request(Command::OpenRead(uri)).map_err(|_| UNAVAILABLE)?;
                let Some((ticket, Command::OpenRead(uri))) = self.owner.dispatch(effect) else { return Err(UNAVAILABLE) };
                self.phase = Phase::Opening(ticket);
                self.work.try_send(Work::Open(ticket, uri, selected)).map_err(|_| UNAVAILABLE)?;
                Ok(Progress::Changed)
            }
            (Phase::Opening(expected), Reply::Open(reply)) if *expected == reply.ticket => {
                let ticket = reply.ticket;
                let Receipt::Opened(_, file) = self.owner.receive(reply).map_err(|_| UNAVAILABLE)?
                    .map_err(message)? else { return Err(UNAVAILABLE) };
                self.phase = Phase::Parsing(ticket);
                self.work.try_send(Work::Parse(ticket, file)).map_err(|_| UNAVAILABLE)?;
                Ok(Progress::Changed)
            }
            (Phase::Parsing(expected), Reply::Parse(ticket, result)) if *expected == ticket =>
                result.map(Progress::Open),
            // Includes any stale reader/error/file. Drop it without disturbing a
            // newer operation or guessing which route is currently visible.
            _ => Ok(Progress::None),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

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
        let stop = Arc::new(AtomicBool::new(false));
        let (work, jobs) = sync_channel(1);
        let mut flow = Flow(Ok(Live {
            owner, phase: Phase::Parsing(current), work, replies: Arc::downgrade(&mailbox),
            stop: stop.clone(),
        }));
        let publishing = mailbox.lock().unwrap();
        assert!(matches!(flow.ready(), Progress::None));
        drop(publishing);
        *mailbox.lock().unwrap() = Some(Reply::Parse(old, Err("old error")));
        assert!(matches!(flow.ready(), Progress::None));
        assert!(matches!(flow.0, Ok(Live { phase: Phase::Parsing(t), .. }) if t == current));
        *mailbox.lock().unwrap() = Some(Reply::Parse(current, Err("current error")));
        assert!(matches!(flow.ready(), Progress::Changed));
        assert_eq!(flow.message(), "current error");
        assert!(stop.load(Ordering::Acquire));
        assert!(jobs.recv().is_err());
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

}
