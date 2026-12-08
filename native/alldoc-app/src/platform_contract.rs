//! AllDoc's requests to a platform owner, not an Android implementation.
//!
//! Keep a lane alive for one logical owner (e.g. a reader selection generation).
//! Retire it when that owner changes. Dispatch immediately before calling a real
//! service, on the same serialized owner context as retirement. An async adapter
//! must carry the original ticket; never reconstruct one from the current route.
//! Cancellation after dispatch discards delivery; it cannot undo an OS operation.
//!
//! At native-ui a8285b8, AppEvent::Action identifies UI activation; the
//! AndroidReadOnlyFieldTarget has stock widget-local copy. Neither delivers
//! app-selected text to the clipboard. At native-ui-components 79845aa,
//! stui_v1_open/close and stui_v1_release manage scenes and frame leases, not
//! provider files. Neither pin supplies the required Rust platform services.
//! Hosts without a real implementation must reply with HostError::Unsupported.

use std::fs::File;
use std::io::{self, Read, Seek, SeekFrom};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;

/// A fresh Back owner for one menu or Reader visit. Exhaustion leaves platform Back unclaimed.
#[cfg(any(target_os = "android", test))]
pub(crate) fn new_back_owner() -> Option<std::num::NonZeroU32> {
    use std::sync::atomic::AtomicU32;
    static NEXT: AtomicU32 = AtomicU32::new(1);
    NEXT.fetch_update(Ordering::Relaxed, Ordering::Relaxed, |n| n.checked_add(1))
        .ok().and_then(std::num::NonZeroU32::new)
}

/// Opaque provider identifier, never a local path or evidence of permission.
#[derive(Clone, Eq, PartialEq)]
pub struct ContentUri(Arc<str>);

impl ContentUri {
    pub fn parse(uri: &str) -> Option<Self> {
        let rest = uri.strip_prefix("content://")?;
        let authority = rest.split(['/', '?', '#']).next()?;
        if authority.is_empty() || uri.chars().any(|c| c.is_control() || c.is_whitespace()) {
            return None;
        }
        Some(Self(uri.into()))
    }

    pub fn as_str(&self) -> &str {
        &self.0
    }
}

#[derive(Clone, Eq, PartialEq)]
pub enum SafTarget {
    Document(ContentUri),
    Tree(ContentUri),
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum OfferedRead {
    Temporary,
    /// The host observed a read grant AND the persistable result flag. This
    /// alone must not mark a recent item as durably accessible.
    MayPersist,
}

/// Host must report Denied rather than returning a selection without read access.
pub struct Selection {
    pub target: SafTarget,
    pub read: OfferedRead,
}

/// A real, owned, read-only provider file. Dropping it closes it, including on
/// rejected or late delivery. Do not infer seekability, size or regular-file
/// semantics; a provider may supply a pipe. No fd integers cross this contract.
pub struct ReadResource(File);

impl ReadResource {
    /// Transfer the same opened descriptor to the document worker after ticket acceptance.
    #[cfg(all(target_os = "android", feature = "external-document-picker"))]
    pub(crate) fn into_file(self) -> File {
        self.0
    }

    /// The host transfers ownership of a file it opened in read-only mode.
    pub fn from_read_only_file(file: File) -> Self {
        Self(file)
    }
}

impl Read for ReadResource {
    fn read(&mut self, dest: &mut [u8]) -> io::Result<usize> {
        self.0.read(dest)
    }
}

impl Seek for ReadResource {
    fn seek(&mut self, pos: SeekFrom) -> io::Result<u64> {
        self.0.seek(pos)
    }
}

pub enum Command {
    /// ACTION_OPEN_DOCUMENT, CATEGORY_OPENABLE, read only, all supported inputs.
    PickDocument,
    /// ACTION_OPEN_DOCUMENT_TREE, read only. Not an openable byte stream.
    PickDirectory,
    /// Query the actual persisted-grant inventory, including after process death.
    InspectPersistedRead(SafTarget),
    PersistRead(SafTarget),
    /// Only the app's grant custodian should request this (grants can be shared
    /// by multiple readers). Closing a resource does not revoke its grant.
    ReleaseRead(SafTarget),
    OpenRead(ContentUri),
    #[cfg(any(test, all(target_os = "android", feature = "managed-document-editor")))]
    OpenIndexedRow,
    /// Exact admitted selection, not a request to look it up again on completion.
    CopyText(String),
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum HostError {
    Unsupported,
    Cancelled,
    Denied,
    NotFound,
    Unavailable,
    Io,
}

/// Positive variants are receipts from the real service. In particular a Copy
/// action from a widget is not Copied; emitting a command is not a receipt.
pub enum Receipt {
    Selected(Selection),
    PersistedReadState(SafTarget, bool),
    Persisted(SafTarget),
    Released(SafTarget),
    Opened(ContentUri, ReadResource),
    #[cfg(any(test, all(target_os = "android", feature = "managed-document-editor")))]
    OpenedIndexedRow(ReadResource),
    Copied,
}

enum Expected {
    Document,
    Directory,
    Inspect(SafTarget),
    Persist(SafTarget),
    Release(SafTarget),
    Open(ContentUri),
    #[cfg(any(test, all(target_os = "android", feature = "managed-document-editor")))]
    IndexedRow,
    Copy,
}

impl Expected {
    fn for_command(command: &Command) -> Self {
        match command {
            Command::PickDocument => Self::Document,
            Command::PickDirectory => Self::Directory,
            Command::InspectPersistedRead(target) => Self::Inspect(target.clone()),
            Command::PersistRead(target) => Self::Persist(target.clone()),
            Command::ReleaseRead(target) => Self::Release(target.clone()),
            #[cfg(any(test, all(target_os = "android", feature = "managed-document-editor")))]
            Command::OpenIndexedRow => Self::IndexedRow,
            Command::OpenRead(uri) => Self::Open(uri.clone()),
            Command::CopyText(_) => Self::Copy,
        }
    }

    fn accepts(&self, receipt: &Receipt) -> bool {
        match (self, receipt) {
            (Self::Document, Receipt::Selected(s)) => matches!(&s.target, SafTarget::Document(_)),
            (Self::Directory, Receipt::Selected(s)) => matches!(&s.target, SafTarget::Tree(_)),
            (Self::Inspect(a), Receipt::PersistedReadState(b, _)) => a == b,
            (Self::Persist(a), Receipt::Persisted(b)) | (Self::Release(a), Receipt::Released(b)) => a == b,
            (Self::Open(a), Receipt::Opened(b, _)) => a == b,
            #[cfg(any(test, all(target_os = "android", feature = "managed-document-editor")))]
            (Self::IndexedRow, Receipt::OpenedIndexedRow(_)) => true,
            (Self::Copy, Receipt::Copied) => true,
            _ => false,
        }
    }
}

#[derive(Clone, Copy, Debug, Eq, Hash, PartialEq)]
pub struct OwnerId(u64);

/// Process-local callback identity, neither an OS handle nor a grant. Never
/// persist it across process death or bind a restored picker result to a new lane.
#[derive(Clone, Copy, Debug, Eq, Hash, PartialEq)]
pub struct Ticket {
    owner: OwnerId,
    serial: u64,
}

impl Ticket {
    pub fn owner(self) -> OwnerId {
        self.owner
    }
}

#[must_use]
pub struct Effect {
    ticket: Ticket,
    command: Command,
}

impl Effect {
    pub fn ticket(&self) -> Ticket {
        self.ticket
    }
}

pub struct HostReply {
    pub ticket: Ticket,
    pub result: Result<Receipt, HostError>,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum RequestError {
    Busy,
    RequiresGrantCustodian,
    IdExhausted,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum ReplyError {
    NotAwaited,
    WrongReceipt,
}

struct Pending {
    expected: Expected,
    dispatched: bool,
}

/// One in-flight operation per owner; use separate owners for independent UI
/// surfaces or background jobs. A fresh owner can never consume old callbacks.
pub struct PlatformOwner {
    id: OwnerId,
    grant_custodian: bool,
    serial: u64,
    pending: Option<Pending>,
}

impl PlatformOwner {
    pub fn new() -> Result<Self, RequestError> {
        Self::with_role(false)
    }

    /// Hold this owner at app lifetime, independent of the initiating UI.
    /// Persist/release receipts update grant accounting even if that UI retired.
    /// Reconcile from the OS after process loss or an ambiguous host failure.
    pub fn for_grant_custodian() -> Result<Self, RequestError> {
        Self::with_role(true)
    }

    fn with_role(grant_custodian: bool) -> Result<Self, RequestError> {
        static NEXT: AtomicU64 = AtomicU64::new(1);
        let id = NEXT.fetch_update(Ordering::Relaxed, Ordering::Relaxed, |id| id.checked_add(1))
            .map_err(|_| RequestError::IdExhausted)?;
        Ok(Self { id: OwnerId(id), grant_custodian, serial: 0, pending: None })
    }

    pub fn id(&self) -> OwnerId {
        self.id
    }

    pub fn request(&mut self, command: Command) -> Result<Effect, RequestError> {
        if !self.grant_custodian && matches!(&command, Command::PersistRead(_) | Command::ReleaseRead(_)) {
            return Err(RequestError::RequiresGrantCustodian);
        }
        if self.pending.is_some() {
            return Err(RequestError::Busy);
        }
        self.serial = self.serial.checked_add(1).ok_or(RequestError::IdExhausted)?;
        self.pending = Some(Pending { expected: Expected::for_command(&command), dispatched: false });
        Ok(Effect { ticket: Ticket { owner: self.id, serial: self.serial }, command })
    }

    fn matches(&self, ticket: Ticket) -> bool {
        ticket.owner == self.id && ticket.serial == self.serial && self.pending.is_some()
    }

    /// Withdraw just this request; an old cancellation cannot affect its successor.
    pub fn cancel(&mut self, ticket: Ticket) -> bool {
        if !self.matches(ticket) {
            return false;
        }
        // Once submitted these operations change process-wide OS state. Their
        // custodian must receive the outcome, not cancel with a transient view.
        if self.pending.as_ref().is_some_and(|p| p.dispatched &&
            matches!(&p.expected, Expected::Persist(_) | Expected::Release(_))) {
            return false;
        }
        self.pending = None;
        true
    }

    /// No queued stale picker, grant change or clipboard write may reach the host.
    pub fn dispatch(&mut self, effect: Effect) -> Option<(Ticket, Command)> {
        if !self.matches(effect.ticket) {
            return None;
        }
        let pending = self.pending.as_mut()?;
        if pending.dispatched {
            return None;
        }
        pending.dispatched = true;
        Some((effect.ticket, effect.command))
    }

    /// Outer error: rejected delivery. Inner error: real host failure/cancellation.
    /// A malformed terminal receipt fails closed and vacates the lane.
    pub fn receive(&mut self, reply: HostReply) -> Result<Result<Receipt, HostError>, ReplyError> {
        if !self.matches(reply.ticket) || !self.pending.as_ref().is_some_and(|p| p.dispatched) {
            return Err(ReplyError::NotAwaited);
        }
        let pending = self.pending.take().ok_or(ReplyError::NotAwaited)?;
        if let Ok(receipt) = &reply.result {
            if !pending.expected.accepts(receipt) {
                return Err(ReplyError::WrongReceipt);
            }
        }
        Ok(reply.result)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn uri() -> ContentUri {
        ContentUri::parse("content://provider/document/a%2Fb").unwrap()
    }

    fn dispatch(owner: &mut PlatformOwner, cmd: Command) -> Ticket {
        let effect = owner.request(cmd).unwrap();
        owner.dispatch(effect).unwrap().0
    }

    fn deliver(owner: &mut PlatformOwner, ticket: Ticket, receipt: Receipt)
        -> Result<Result<Receipt, HostError>, ReplyError>
    {
        owner.receive(HostReply { ticket, result: Ok(receipt) })
    }

    #[test]
    fn uri_is_opaque_and_not_a_path() {
        assert_eq!(uri().as_str(), "content://provider/document/a%2Fb");
        for invalid in ["file:///cache/a", "/cache/a", "content:///doc", "content://?id", "content://p/\0"] {
            assert!(ContentUri::parse(invalid).is_none());
        }
    }

    #[test]
    fn selection_is_not_proof_of_persistence_or_open() {
        let owner = &mut PlatformOwner::new().unwrap();
        let ticket = dispatch(owner, Command::PickDocument);
        let selected = Selection { target: SafTarget::Document(uri()), read: OfferedRead::MayPersist };
        let Ok(Ok(Receipt::Selected(s))) = deliver(owner, ticket, Receipt::Selected(selected)) else {
            panic!("picker result lost")
        };
        assert!(matches!(owner.request(Command::PersistRead(s.target.clone())),
                         Err(RequestError::RequiresGrantCustodian)));
        let owner = &mut PlatformOwner::for_grant_custodian().unwrap();
        let persist = dispatch(owner, Command::PersistRead(s.target));
        assert!(matches!(owner.receive(HostReply { ticket: persist, result: Err(HostError::Denied) }),
                         Ok(Err(HostError::Denied))));
        assert!(matches!(deliver(owner, persist, Receipt::Persisted(SafTarget::Document(uri()))),
                         Err(ReplyError::NotAwaited)));
    }

    #[test]
    fn tree_result_and_grant_must_match_operation_and_target() {
        let owner = &mut PlatformOwner::new().unwrap();
        let tree = SafTarget::Tree(uri());
        let picker = dispatch(owner, Command::PickDirectory);
        let selected = Selection { target: tree.clone(), read: OfferedRead::MayPersist };
        assert!(matches!(deliver(owner, picker, Receipt::Selected(selected)), Ok(Ok(Receipt::Selected(_)))));
        let owner = &mut PlatformOwner::for_grant_custodian().unwrap();
        let ticket = dispatch(owner, Command::PersistRead(tree.clone()));
        assert!(!owner.cancel(ticket));
        assert!(matches!(deliver(owner, ticket, Receipt::Persisted(tree.clone())), Ok(Ok(Receipt::Persisted(_)))));
        let inspect = dispatch(owner, Command::InspectPersistedRead(tree.clone()));
        assert!(matches!(deliver(owner, inspect, Receipt::PersistedReadState(tree.clone(), true)),
                         Ok(Ok(Receipt::PersistedReadState(_, true)))));
        let release = dispatch(owner, Command::ReleaseRead(tree));
        assert!(matches!(deliver(owner, release, Receipt::Released(SafTarget::Document(uri()))),
                         Err(ReplyError::WrongReceipt)));
    }

    #[test]
    fn copy_cannot_dispatch_after_owner_or_selection_changes() {
        let a = &mut PlatformOwner::new().unwrap();
        let b = &mut PlatformOwner::new().unwrap();
        let queued = a.request(Command::CopyText("old".into())).unwrap();
        let stale = queued.ticket();
        assert!(a.cancel(stale));
        let current = a.request(Command::CopyText("a\tβ\n".into())).unwrap();
        assert!(a.dispatch(queued).is_none());
        assert!(!a.cancel(stale));
        assert!(matches!(deliver(a, current.ticket(), Receipt::Copied), Err(ReplyError::NotAwaited)));
        let (ticket, command) = a.dispatch(current).unwrap();
        assert!(matches!(command, Command::CopyText(text) if text == "a\tβ\n"));
        let other = dispatch(b, Command::CopyText("other".into()));
        assert_ne!(ticket.owner(), other.owner());
        assert!(matches!(deliver(b, ticket, Receipt::Copied), Err(ReplyError::NotAwaited)));
        assert!(matches!(a.request(Command::PickDirectory), Err(RequestError::Busy)));
        assert!(matches!(deliver(a, ticket, Receipt::Copied), Ok(Ok(Receipt::Copied))));
        assert!(matches!(deliver(a, ticket, Receipt::Copied), Err(ReplyError::NotAwaited)));
        assert!(matches!(b.receive(HostReply { ticket: other, result: Err(HostError::Unsupported) }),
                         Ok(Err(HostError::Unsupported))));
    }

    #[cfg(unix)]
    #[test]
    fn rejected_open_drops_owned_descriptor() {
        use std::os::fd::OwnedFd;
        use std::os::unix::net::UnixStream;

        let owner = &mut PlatformOwner::new().unwrap();
        let old = dispatch(owner, Command::OpenRead(uri()));
        assert!(owner.cancel(old));
        let new = dispatch(owner, Command::OpenRead(uri()));
        let (provider, mut observer) = UnixStream::pair().unwrap();
        observer.set_nonblocking(true).unwrap();
        let resource = ReadResource::from_read_only_file(File::from(OwnedFd::from(provider)));
        assert!(matches!(deliver(owner, old, Receipt::Opened(uri(), resource)), Err(ReplyError::NotAwaited)));
        assert_eq!(observer.read(&mut [0]).unwrap(), 0); // EOF, not WouldBlock.
        assert!(owner.cancel(new));
    }
}
