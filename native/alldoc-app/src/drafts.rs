//! App-owned Markdown save/return state; the reducer itself never opens a document.
use std::sync::{
    atomic::{AtomicU64, Ordering},
    Arc,
};

pub const SOURCE_LIMIT: usize = 512 * 1024;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum TextError { TooLarge, InvalidUtf8, InvalidCharacter, MixedLineEndings }

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct Codec {
    pub bom: bool,
    pub crlf: bool,
}

impl Codec {
    /// Admit a complete original without silently transcoding it.
    pub fn decode(bytes: &[u8]) -> Result<(Self, String), TextError> {
        if bytes.len() > SOURCE_LIMIT {
            return Err(TextError::TooLarge);
        }
        let bom = bytes.starts_with(b"\xef\xbb\xbf");
        let body = if bom { &bytes[3..] } else { bytes };
        let text = std::str::from_utf8(body).map_err(|_| TextError::InvalidUtf8)?;
        let mut crlf = false;
        let mut lf = false;
        for (i, byte) in body.iter().copied().enumerate() {
            match byte {
                0 => return Err(TextError::InvalidCharacter),
                b'\r' if body.get(i + 1) != Some(&b'\n') => return Err(TextError::InvalidCharacter),
                b'\r' => crlf = true,
                b'\n' if i == 0 || body[i - 1] != b'\r' => lf = true,
                _ => (),
            }
        }
        if crlf && lf {
            return Err(TextError::MixedLineEndings);
        }
        let text = if crlf { text.replace("\r\n", "\n") } else { text.to_owned() };
        Ok((Self { bom, crlf }, text))
    }

    /// Decode a checkpoint with the recorded policy. Do not sniff a BOM:
    /// a BOM-less draft may legitimately begin with U+FEFF as content.
    pub fn decode_recorded(self, bytes: &[u8]) -> Result<String, TextError> {
        if bytes.len() > SOURCE_LIMIT {
            return Err(TextError::TooLarge);
        }
        let bytes = if self.bom {
            bytes.strip_prefix(b"\xef\xbb\xbf").ok_or(TextError::InvalidCharacter)?
        } else {
            bytes
        };
        let text = std::str::from_utf8(bytes).map_err(|_| TextError::InvalidUtf8)?;
        let mut previous_cr = false;
        for byte in bytes.iter().copied() {
            if byte == 0 || previous_cr && byte != b'\n'
                || byte == b'\r' && !self.crlf || byte == b'\n' && self.crlf && !previous_cr
            {
                return Err(TextError::InvalidCharacter);
            }
            previous_cr = byte == b'\r';
        }
        if previous_cr {
            return Err(TextError::InvalidCharacter);
        }
        Ok(if self.crlf { text.replace("\r\n", "\n") } else { text.to_owned() })
    }

    pub fn encoded_len(self, text: &str) -> Result<usize, TextError> {
        let mut size = text.len().saturating_add(if self.bom { 3 } else { 0 });
        if size > SOURCE_LIMIT {
            return Err(TextError::TooLarge);
        }
        for byte in text.bytes() {
            match byte {
                0 | b'\r' => return Err(TextError::InvalidCharacter),
                b'\n' if self.crlf => size += 1,
                _ => (),
            }
        }
        if size > SOURCE_LIMIT { Err(TextError::TooLarge) } else { Ok(size) }
    }

    pub fn encode(self, text: &str) -> Result<Vec<u8>, TextError> {
        let mut bytes = Vec::with_capacity(self.encoded_len(text)?);
        if self.bom {
            bytes.extend_from_slice(b"\xef\xbb\xbf");
        }
        if self.crlf {
            for (i, line) in text.split('\n').enumerate() {
                if i != 0 { bytes.extend_from_slice(b"\r\n"); }
                bytes.extend_from_slice(line.as_bytes());
            }
        } else {
            bytes.extend_from_slice(text.as_bytes());
        }
        Ok(bytes)
    }
}

/// Worker-normalized provider ID. Alternate URI spellings must normalize to
/// the same key; the worker must also reject physical aliases.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct DocumentKey {
    pub authority: Arc<str>,
    pub document_id: Arc<str>,
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct Source {
    pub display_name: Arc<str>,
    pub input_sha256: [u8; 32],
    pub original: Option<DocumentKey>,
    pub imported_from: Option<DocumentKey>,
}

/// Binding checked against the admitted caller and request by the platform,
/// not supplied by the editor. This grants no document write authority.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct ReturnBinding {
    pub caller: Arc<str>,
    pub request_id: Arc<str>,
    pub source_token: Arc<str>,
    pub input_sha256: [u8; 32],
    /// Fingerprint of the complete platform-verified caller/request envelope.
    pub envelope_sha256: [u8; 32],
    pub result_limit: usize,
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub enum Scope {
    AppDraft,
    External(Arc<ReturnBinding>),
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct SavedDraft {
    pub scope: Scope,
    pub id: Arc<str>,
    pub source: Arc<Source>,
    pub codec: Codec,
    pub revision: u64,
    /// Exact private checkpoint-record fingerprint, not a hash of visible text.
    /// Copy bookkeeping belongs to a separate journal so it cannot reset this base.
    pub seal: [u8; 32],
    pub text: Arc<String>,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum AdmissionError { WrongSource, EmptyDraftId, InvalidText(TextError) }

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
/// Process-local correlation only. The worker binds a ticket to a durable,
/// collision-resistant journal identity before staging; it must not use it
/// as a durable ID across process restarts.
pub struct Ticket(u64);

fn ticket() -> Ticket {
    static NEXT: AtomicU64 = AtomicU64::new(1);
    Ticket(NEXT.fetch_update(Ordering::Relaxed, Ordering::Relaxed, |n| n.checked_add(1))
        .expect("draft ticket space exhausted"))
}

/// Only the exact Create Document callback may supply a candidate. This data
/// alone grants no write authority: see the contract on WriteNewCopy.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct NewDocument {
    pub key: DocumentKey,
    pub picker_grant: Arc<str>,
}

/// Verified app-private receipt/payload handle, not an arbitrary document URI.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct ReturnArtifact(pub Arc<str>);

#[derive(Clone, Debug, Eq, PartialEq)]
pub enum Problem {
    InvalidText(TextError),
    RevisionExhausted,
    ReturnTooLarge,
    NotPublished(Arc<str>),
    Uncertain(Arc<str>),
    Conflict(Arc<str>),
    Worker(Arc<str>),
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub enum CopyOutcome {
    Saved,
    CancelledBeforeWrite,
    CancelledPossiblyIncomplete,
    RejectedDestination,
    Failed(Arc<str>),
    Unknown(Arc<str>),
}

/// The private journal worker verified this state and the pinned snapshot.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum RetainedCopy {
    AwaitingPicker,
    WriterLost,
    NeedsReview,
}

pub struct CopyResume {
    pub request: Ticket,
    pub journal_id: Arc<str>,
    pub next: Option<Effect>,
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub enum CopyWrite {
    Written,
    Cancelled { may_be_incomplete: bool },
    RejectedDestination,
    Failed(Arc<str>),
    Interrupted(Arc<str>),
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub enum Recovery {
    /// Exact mutation proven unpublished, with base unchanged.
    AtBase,
    /// Exact mutation proven committed by its private receipt.
    Committed { seal: [u8; 32] },
    /// Matching text at a different revision is not proof of publication.
    Conflict(Arc<str>),
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub enum Action {
    Edit(String),
    SaveDraft,
    SaveCopy,
    /// After composition settles and the field is retired. Its final accepted
    /// text must already have arrived via Edit.
    ReturnEdits,
    /// Same input retirement rule as ReturnEdits. Failed flush retains the editor.
    Back,
    Stop,
    Retry,
    AcknowledgeUnknownCopy,
    ContinuePicker,
    TakeReconciledReturn,
    TakePublishedReturn,
    TakeCancelled,
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub enum Effect {
    /// Private durable compare-and-swap (both record and receipt).
    /// Mutation identifies the exact submission for reconciliation.
    Checkpoint { job: Ticket, mutation: Ticket, base: SavedDraft, text: Arc<String> },
    InspectCheckpoint { job: Ticket, mutation: Ticket, base: SavedDraft, text: Arc<String> },
    /// Persist the pinned snapshot and claim the exclusive copy slot before
    /// launching a picker. Encode using its recorded codec.
    StageCopy { job: Ticket, request: Ticket, snapshot: SavedDraft },
    PickNewDocument { route: Ticket, request: Ticket, suggested_name: String },
    StopPicker { request: Ticket },
    /// Mark Writing durably for this exact picker grant first. Verify a single
    /// writable zero-byte regular document, refuse original/import keys and
    /// physical aliases, obtain a non-truncating handle and recheck its identity
    /// and emptiness before writing. Never delete/truncate the selected file.
    WriteNewCopy { job: Ticket, request: Ticket, snapshot: SavedDraft, destination: NewDocument },
    /// Idempotent private journal update for the exact request/outcome.
    /// A retry never opens a destination again.
    RecordCopy { job: Ticket, request: Ticket, outcome: CopyOutcome },
    ReviewCopy { job: Ticket, request: Ticket },
    /// Validate the saved snapshot and caller binding under the isolated lease.
    /// Durably publish encoded output and receipt in private storage, release
    /// custody, then report completion. Never write to the input.
    PublishReturn { job: Ticket, snapshot: SavedDraft },
    /// Reconcile only the frozen publication. No replacement edits or input reopen.
    ReconcileReturn { job: Ticket, snapshot: SavedDraft },
    /// Cooperative only: the original worker's receipt still settles the job.
    CancelWorker { job: Ticket },
    /// Release the external request lease after checkpointing has drained.
    CloseExternal { job: Ticket, binding: Arc<ReturnBinding> },
    ReturnToCaller { route: Ticket, artifact: ReturnArtifact },
    /// Back after publication acceptance never delivers edited bytes.
    ReturnAbandoned { route: Ticket, binding: Arc<ReturnBinding> },
    ExternalCancelled { route: Ticket, binding: Arc<ReturnBinding> },
    Leave { route: Ticket },
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub enum Completion {
    Checkpoint(Result<[u8; 32], Problem>),
    CheckpointInspected(Result<Recovery, Problem>),
    CopyStaged(Result<(), Problem>),
    CopyWritten(CopyWrite),
    CopyRecorded(Result<(), Problem>),
    CopyReviewed(Result<(), Problem>),
    /// Handoff never accepted; the same editor can resume. Once accepted,
    /// even an I/O failure must use ReturnPublished(Err(...)) instead.
    ReturnDeclined(Problem),
    ReturnPublished(Result<ReturnArtifact, Problem>),
    ExternalClosed(Result<(), Problem>),
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Phase {
    Ready, Dirty, Saving, PreparingCopy, AwaitingPicker, WritingCopy, Stopping,
    RecordingCopy, ReviewCopy, Recovering, StoragePaused, Failed, Publishing, ReturnReady, Closing, CancelledReady, Closed,
}

#[derive(Clone, Copy)]
enum Goal { Save, Copy(Ticket), Return(Ticket), Leave(Ticket) }

impl Goal {
    fn route(self) -> Option<Ticket> {
        match self {
            Self::Save => None,
            Self::Copy(route) | Self::Return(route) | Self::Leave(route) => Some(route),
        }
    }
}

struct Checkpoint {
    mutation: Ticket,
    text: Arc<String>,
    goal: Goal,
}

enum Continuation {
    Checkpoint(Checkpoint),
    Inspect(Checkpoint),
    StageCopy { request: Ticket, route: Ticket },
    CopyWrite(Ticket),
    CopyReceipt(Ticket, CopyOutcome),
    ReviewCopy(Ticket),
    Return(Option<Ticket>),
    Close,
}

enum Operation {
    Idle,
    Running { job: Ticket, next: Continuation, stopping: bool },
    CheckpointFailed { checkpoint: Checkpoint, inspect: bool },
    RecoveryBlocked,
    CopyStageFailed { request: Ticket, stopping: bool },
    Picker(Ticket),
    CopyReceiptFailed(Ticket, CopyOutcome),
    CopyReview(Ticket),
    ReturnFailed,
    ReturnReady { route: Option<Ticket>, artifact: ReturnArtifact },
    CloseFailed,
    CancelledReady,
    Closed,
}

/// Retain this owner across route recreation. The store supplies a verified
/// SavedDraft (and the admitted lease for an external scope).
pub struct Drafts {
    saved: SavedDraft,
    text: Arc<String>,
    route: Option<Ticket>,
    op: Operation,
    writes_paused: bool,
    held_picker: Option<(Ticket, Option<NewDocument>)>,
    copy_snapshot: Option<SavedDraft>,
    last_copy: Option<CopyOutcome>,
    copied_revision: Option<u64>,
    issue: Option<Problem>,
}

impl Drafts {
    pub fn from_saved(saved: SavedDraft) -> Result<Self, AdmissionError> {
        if saved.id.is_empty() {
            return Err(AdmissionError::EmptyDraftId);
        }
        if let Scope::External(binding) = &saved.scope {
            if binding.input_sha256 != saved.source.input_sha256 {
                return Err(AdmissionError::WrongSource);
            }
        }
        saved.codec.encoded_len(&saved.text).map_err(AdmissionError::InvalidText)?;
        Ok(Self {
            text: Arc::clone(&saved.text), saved, route: None, op: Operation::Idle,
            writes_paused: false, held_picker: None,
            copy_snapshot: None, last_copy: None, copied_revision: None, issue: None,
        })
    }

    /// Reopen an already published request using the platform's verified receipt
    /// after lease release. No attachment can take it as an original callback.
    pub fn from_published(saved: SavedDraft, artifact: ReturnArtifact) -> Result<Self, AdmissionError> {
        if !matches!(&saved.scope, Scope::External(_)) {
            return Err(AdmissionError::WrongSource);
        }
        let mut owner = Self::from_saved(saved)?;
        owner.op = Operation::ReturnReady { route: None, artifact };
        Ok(owner)
    }

    /// Reopen a staged publication using the worker-verified, exact pinned
    /// snapshot. The worker must reject recovery against a newer checkpoint.
    pub fn from_interrupted_return(saved: SavedDraft) -> Result<Self, AdmissionError> {
        if !matches!(&saved.scope, Scope::External(_)) {
            return Err(AdmissionError::WrongSource);
        }
        let mut owner = Self::from_saved(saved)?;
        owner.op = Operation::ReturnFailed;
        owner.issue = Some(Problem::Uncertain("Return receipt needs reconciliation".into()));
        Ok(owner)
    }

    /// Rebind an unresolved durable copy after restart. Register the returned
    /// ticket-to-journal mapping before dispatching next or accepting callbacks.
    /// Never launch another picker or resume writing a potentially partial file.
    pub fn resume_copy(
        &mut self,
        journal_id: Arc<str>,
        snapshot: SavedDraft,
        retained: RetainedCopy,
    ) -> Option<CopyResume> {
        if !matches!(self.op, Operation::Idle) || self.saved.scope != Scope::AppDraft
            || snapshot.scope != self.saved.scope || snapshot.id != self.saved.id
            || snapshot.source != self.saved.source || snapshot.codec != self.saved.codec
            || snapshot.revision > self.saved.revision || journal_id.is_empty()
            || snapshot.codec.encoded_len(&snapshot.text).is_err()
        {
            return None;
        }
        let request = ticket();
        self.copy_snapshot = Some(snapshot);
        let next = match retained {
            RetainedCopy::AwaitingPicker => {
                self.op = Operation::Picker(request);
                None
            }
            RetainedCopy::WriterLost => Some(self.record_copy(
                request, CopyOutcome::Unknown("Previous copy writer stopped without a receipt".into()),
            )),
            RetainedCopy::NeedsReview => {
                self.op = Operation::CopyReview(request);
                None
            }
        };
        Some(CopyResume { request, journal_id, next })
    }

    /// An external attachment must be re-admitted against the same binding.
    /// Replacing the route never replaces the worker owner.
    pub fn attach(&mut self, admitted: &Scope) -> Option<Ticket> {
        if admitted != &self.saved.scope || matches!(self.op, Operation::Closed) {
            return None;
        }
        let route = ticket();
        self.route = Some(route);
        Some(route)
    }

    pub fn detach(&mut self, route: Ticket) {
        if self.route == Some(route) {
            self.route = None;
        }
    }

    /// Called by private-store recovery revoking admission. Accepted I/O still
    /// settles, but no completion can carry an old output/navigation intent
    /// across this barrier. Workers recheck admission before starting mutation.
    pub fn pause_writes(&mut self) {
        self.writes_paused = true;
        if let Operation::Running { next, stopping, .. } = &mut self.op {
            match next {
                Continuation::Checkpoint(checkpoint) | Continuation::Inspect(checkpoint) => {
                    checkpoint.goal = Goal::Save;
                    *stopping = true;
                }
                Continuation::StageCopy { .. } => *stopping = true,
                _ => (),
            }
        }
    }

    /// Invoke only after strict private-store recovery. Does not replay held
    /// picker grants, start writes, or replace live text.
    pub fn resume_writes(&mut self) { self.writes_paused = false; }

    pub fn has_held_picker(&self) -> bool { self.held_picker.is_some() }

    pub fn saved(&self) -> &SavedDraft { &self.saved }
    pub fn text(&self) -> &str { self.text.as_str() }
    pub fn dirty(&self) -> bool { !Arc::ptr_eq(&self.text, &self.saved.text) }
    pub fn issue(&self) -> Option<&Problem> { self.issue.as_ref() }
    pub fn last_copy(&self) -> Option<&CopyOutcome> { self.last_copy.as_ref() }
    pub fn copied_revision(&self) -> Option<u64> { self.copied_revision }

    pub fn phase(&self) -> Phase {
        use Operation::*;
        match &self.op {
            Idle | Picker(_) if self.writes_paused => Phase::StoragePaused,
            Idle if self.dirty() => Phase::Dirty,
            Idle => Phase::Ready,
            Running { stopping: true, .. } => Phase::Stopping,
            Running { next, .. } => match next {
                Continuation::Checkpoint(_) => Phase::Saving,
                Continuation::Inspect(_) => Phase::Recovering,
                Continuation::StageCopy { .. } => Phase::PreparingCopy,
                Continuation::CopyWrite(_) => Phase::WritingCopy,
                Continuation::CopyReceipt(..) => Phase::RecordingCopy,
                Continuation::ReviewCopy(_) => Phase::ReviewCopy,
                Continuation::Return(_) => Phase::Publishing,
                Continuation::Close => Phase::Closing,
            },
            Picker(_) => Phase::AwaitingPicker,
            CopyReview(_) => Phase::ReviewCopy,
            ReturnReady { .. } => Phase::ReturnReady,
            CancelledReady => Phase::CancelledReady,
            Closed => Phase::Closed,
            _ => Phase::Failed,
        }
    }

    pub fn can_edit(&self) -> bool {
        if self.writes_paused { return false; }
        match &self.op {
            Operation::Running { next: Continuation::Checkpoint(checkpoint), .. } => {
                matches!(checkpoint.goal, Goal::Save | Goal::Copy(_))
            }
            Operation::Running { next: Continuation::Return(_) | Continuation::Close, .. }
            | Operation::ReturnReady { .. } | Operation::ReturnFailed | Operation::CloseFailed
            | Operation::RecoveryBlocked | Operation::CancelledReady | Operation::Closed => false,
            _ => true,
        }
    }

    pub fn act(&mut self, route: Ticket, action: Action) -> Vec<Effect> {
        if self.route != Some(route) {
            return Vec::new();
        }
        match action {
            Action::Edit(text) if self.can_edit() && self.text.as_str() != text.as_str() => {
                match self.saved.codec.encoded_len(&text) {
                    Ok(_) => {
                        if matches!(self.issue, Some(Problem::InvalidText(_))) {
                            self.issue = None;
                        }
                        self.text = if self.saved.text.as_str() == text.as_str() {
                            Arc::clone(&self.saved.text)
                        } else {
                            Arc::new(text)
                        };
                    }
                    Err(error) if self.issue.is_none() || matches!(self.issue, Some(Problem::InvalidText(_))) => {
                        self.issue = Some(Problem::InvalidText(error));
                    }
                    Err(_) => (),
                }
                None
            }
            Action::SaveDraft => self.request(Goal::Save),
            Action::SaveCopy if self.saved.scope == Scope::AppDraft => self.request(Goal::Copy(route)),
            Action::ReturnEdits if matches!(&self.saved.scope, Scope::External(_)) => self.request(Goal::Return(route)),
            Action::Back if matches!(self.op, Operation::ReturnReady { .. } | Operation::ReturnFailed) => {
                self.op = Operation::Closed;
                let Scope::External(binding) = &self.saved.scope else { unreachable!() };
                Some(Effect::ReturnAbandoned { route, binding: Arc::clone(binding) })
            }
            Action::Back => self.request(Goal::Leave(route)),
            Action::Stop => return self.stop(),
            Action::Retry if !self.writes_paused => self.retry(route),
            Action::ContinuePicker if !self.writes_paused => self.held_picker.take()
                .and_then(|(request, destination)| self.picker_returned(request, destination)),
            Action::AcknowledgeUnknownCopy if !self.writes_paused => match self.op {
                Operation::CopyReview(request) => Some(self.review(request)),
                _ => None,
            },
            Action::TakePublishedReturn => self.take_return(route, false),
            Action::TakeReconciledReturn => self.take_return(route, true),
            Action::TakeCancelled if matches!(self.op, Operation::CancelledReady) => Some(self.take_cancelled(route)),
            _ => None,
        }.into_iter().collect()
    }

    fn request(&mut self, goal: Goal) -> Option<Effect> {
        if self.writes_paused { return None; }
        match &mut self.op {
            Operation::Idle => self.advance(goal),
            Operation::Running { next: Continuation::Checkpoint(checkpoint), stopping: false, .. }
                if (matches!(checkpoint.goal, Goal::Save)
                    || checkpoint.goal.route().is_some_and(|route| Some(route) != self.route))
                    && !matches!(goal, Goal::Save) =>
            {
                checkpoint.goal = goal;
                None
            }
            _ => None,
        }
    }

    fn advance(&mut self, goal: Goal) -> Option<Effect> {
        if self.writes_paused { return None; }
        let goal = match goal {
            Goal::Copy(route) | Goal::Return(route) | Goal::Leave(route) if self.route != Some(route) => Goal::Save,
            _ => goal,
        };
        if self.dirty() {
            if self.saved.revision == u64::MAX {
                self.issue = Some(Problem::RevisionExhausted);
                return None;
            }
            return Some(self.checkpoint(Checkpoint {
                mutation: ticket(), text: Arc::clone(&self.text), goal,
            }, false));
        }
        match goal {
            Goal::Save => None,
            Goal::Copy(route) => {
                self.copy_snapshot = Some(self.saved.clone());
                Some(self.stage_copy(ticket(), route))
            }
            Goal::Return(route) => {
                let Scope::External(binding) = &self.saved.scope else { unreachable!() };
                if self.saved.codec.encoded_len(&self.saved.text).expect("verified text") > binding.result_limit {
                    self.issue = Some(Problem::ReturnTooLarge);
                    None
                } else {
                    Some(self.publish(Some(route)))
                }
            }
            Goal::Leave(route) => Some(self.close(route)),
        }
    }

    pub fn picker_returned(&mut self, request: Ticket, destination: Option<NewDocument>) -> Option<Effect> {
        if !matches!(self.op, Operation::Picker(current) if current == request) {
            return None;
        }
        if self.writes_paused || self.held_picker.is_some() {
            if self.held_picker.is_none() {
                self.held_picker = Some((request, destination));
            }
            return None;
        }
        let Some(destination) = destination else {
            return Some(self.record_copy(request, CopyOutcome::CancelledBeforeWrite));
        };
        let snapshot = self.copy_pin();
        let source = &snapshot.source;
        if destination.picker_grant.is_empty() || destination.key.authority.is_empty()
            || destination.key.document_id.is_empty()
            || [source.original.as_ref(), source.imported_from.as_ref()].contains(&Some(&destination.key))
        {
            return Some(self.record_copy(request, CopyOutcome::RejectedDestination));
        }
        let job = self.run(Continuation::CopyWrite(request));
        Some(Effect::WriteNewCopy { job, request, snapshot, destination })
    }

    /// Terminal receipts are delivered to the retained owner, not to its view.
    /// Duplicate, wrong-kind, and retired-worker receipts have no effect.
    pub fn complete(&mut self, job: Ticket, completion: Completion) -> Option<Effect> {
        let Operation::Running { job: current, next, .. } = &self.op else { return None };
        if *current != job || !next.accepts(&completion) {
            return None;
        }
        let Operation::Running { next, stopping, .. } = std::mem::replace(&mut self.op, Operation::Idle)
            else { unreachable!() };
        match (next, completion) {
            (Continuation::Checkpoint(checkpoint), Completion::Checkpoint(Ok(seal))) => {
                self.commit(checkpoint.text, seal);
                if stopping { None } else { self.advance(checkpoint.goal) }
            }
            (Continuation::Checkpoint(mut checkpoint), Completion::Checkpoint(Err(problem))) => {
                // A recovery button may retry the save, but must not secretly
                // relaunch output or resume an abandoned navigation callback.
                checkpoint.goal = Goal::Save;
                let inspect = !matches!(&problem, Problem::NotPublished(_));
                self.op = Operation::CheckpointFailed { checkpoint, inspect };
                self.issue = Some(problem);
                None
            }
            (Continuation::Inspect(checkpoint), Completion::CheckpointInspected(Ok(Recovery::Committed { seal }))) => {
                self.commit(checkpoint.text, seal);
                if stopping { None } else { self.advance(Goal::Save) }
            }
            (Continuation::Inspect(_), Completion::CheckpointInspected(Ok(Recovery::AtBase))) => {
                self.issue = None;
                if stopping { None } else { self.advance(Goal::Save) }
            }
            (Continuation::Inspect(_), Completion::CheckpointInspected(Ok(Recovery::Conflict(message)))) => {
                self.op = Operation::RecoveryBlocked;
                self.issue = Some(Problem::Conflict(message));
                None
            }
            (Continuation::Inspect(checkpoint), Completion::CheckpointInspected(Err(problem))) => {
                self.op = Operation::CheckpointFailed { checkpoint, inspect: true };
                self.issue = Some(problem);
                None
            }
            (Continuation::StageCopy { request, route }, Completion::CopyStaged(Ok(()))) => {
                if self.writes_paused {
                    // Retry stages the same journal ID idempotently after recovery.
                    self.op = Operation::CopyStageFailed { request, stopping: true };
                    None
                } else if stopping || self.route != Some(route) {
                    Some(self.record_copy(request, CopyOutcome::CancelledBeforeWrite))
                } else {
                    let name = &self.copy_snapshot.as_ref().expect("pin").source.display_name;
                    let stem = name.rsplit_once('.').map_or(name.as_ref(), |(stem, _)| stem);
                    let stem = if stem.trim().is_empty() { "Document" } else { stem };
                    let suggested_name = format!("{stem} copy.md");
                    self.op = Operation::Picker(request);
                    Some(Effect::PickNewDocument { route, request, suggested_name })
                }
            }
            (Continuation::StageCopy { request, route }, Completion::CopyStaged(Err(problem))) => {
                self.op = Operation::CopyStageFailed { request, stopping: stopping || self.route != Some(route) };
                self.issue = Some(problem);
                None
            }
            (Continuation::CopyWrite(request), Completion::CopyWritten(result)) => {
                let outcome = match result {
                    CopyWrite::Written => CopyOutcome::Saved,
                    CopyWrite::RejectedDestination => CopyOutcome::RejectedDestination,
                    CopyWrite::Failed(message) => CopyOutcome::Failed(message),
                    CopyWrite::Interrupted(message) => CopyOutcome::Unknown(message),
                    CopyWrite::Cancelled { may_be_incomplete: true } if stopping => CopyOutcome::CancelledPossiblyIncomplete,
                    CopyWrite::Cancelled { may_be_incomplete: false } if stopping => CopyOutcome::CancelledBeforeWrite,
                    CopyWrite::Cancelled { .. } => CopyOutcome::Unknown("Copy worker was interrupted".into()),
                };
                Some(self.record_copy(request, outcome))
            }
            (Continuation::CopyReceipt(request, outcome), Completion::CopyRecorded(Ok(()))) => {
                if outcome == CopyOutcome::Saved {
                    self.copied_revision = Some(self.copy_pin().revision);
                }
                if matches!(&outcome, CopyOutcome::Unknown(_)) {
                    self.op = Operation::CopyReview(request);
                } else {
                    self.copy_snapshot = None;
                }
                self.last_copy = Some(outcome);
                self.issue = None;
                None
            }
            (Continuation::CopyReceipt(request, outcome), Completion::CopyRecorded(Err(problem))) => {
                self.op = Operation::CopyReceiptFailed(request, outcome);
                self.issue = Some(problem);
                None
            }
            (Continuation::ReviewCopy(_), Completion::CopyReviewed(Ok(()))) => {
                self.copy_snapshot = None;
                self.issue = None;
                None
            }
            (Continuation::ReviewCopy(request), Completion::CopyReviewed(Err(problem))) => {
                self.op = Operation::CopyReview(request);
                self.issue = Some(problem);
                None
            }
            (Continuation::Return(Some(_)), Completion::ReturnDeclined(problem)) => {
                self.issue = Some(problem);
                None
            }
            (Continuation::Return(route), Completion::ReturnPublished(Ok(artifact))) => {
                self.op = Operation::ReturnReady { route, artifact };
                self.issue = None;
                None
            }
            (Continuation::Return(_), Completion::ReturnPublished(Err(problem))) => {
                self.op = Operation::ReturnFailed;
                self.issue = Some(problem);
                None
            }
            (Continuation::Close, Completion::ExternalClosed(Ok(()))) => {
                self.op = Operation::CancelledReady;
                self.route.map(|route| self.take_cancelled(route))
            }
            (Continuation::Close, Completion::ExternalClosed(Err(problem))) => {
                self.op = Operation::CloseFailed;
                self.issue = Some(problem);
                None
            }
            _ => unreachable!("receipt was checked before taking ownership"),
        }
    }

    fn run(&mut self, next: Continuation) -> Ticket {
        let job = ticket();
        self.op = Operation::Running { job, next, stopping: false };
        job
    }

    fn checkpoint(&mut self, checkpoint: Checkpoint, inspect: bool) -> Effect {
        let text = Arc::clone(&checkpoint.text);
        let base = self.saved.clone();
        let mutation = checkpoint.mutation;
        if inspect {
            let job = self.run(Continuation::Inspect(checkpoint));
            Effect::InspectCheckpoint { job, mutation, base, text }
        } else {
            let job = self.run(Continuation::Checkpoint(checkpoint));
            Effect::Checkpoint { job, mutation, base, text }
        }
    }

    fn commit(&mut self, text: Arc<String>, seal: [u8; 32]) {
        self.saved.revision += 1;
        self.saved.seal = seal;
        if self.text == text {
            self.text = Arc::clone(&text);
        }
        self.saved.text = text;
        if !matches!(self.issue, Some(Problem::InvalidText(_))) {
            self.issue = None;
        }
    }

    fn copy_pin(&self) -> SavedDraft {
        self.copy_snapshot.as_ref().expect("active copy has a pinned draft").clone()
    }

    fn stage_copy(&mut self, request: Ticket, route: Ticket) -> Effect {
        let job = self.run(Continuation::StageCopy { request, route });
        Effect::StageCopy { job, request, snapshot: self.copy_pin() }
    }

    fn record_copy(&mut self, request: Ticket, outcome: CopyOutcome) -> Effect {
        let job = self.run(Continuation::CopyReceipt(request, outcome.clone()));
        Effect::RecordCopy { job, request, outcome }
    }

    fn review(&mut self, request: Ticket) -> Effect {
        let job = self.run(Continuation::ReviewCopy(request));
        Effect::ReviewCopy { job, request }
    }

    fn publish(&mut self, route: Option<Ticket>) -> Effect {
        let job = self.run(Continuation::Return(route));
        let snapshot = self.saved.clone();
        if route.is_some() { Effect::PublishReturn { job, snapshot } }
        else { Effect::ReconcileReturn { job, snapshot } }
    }

    fn close(&mut self, route: Ticket) -> Effect {
        if let Scope::External(binding) = &self.saved.scope {
            let binding = Arc::clone(binding);
            let job = self.run(Continuation::Close);
            Effect::CloseExternal { job, binding }
        } else {
            self.op = Operation::Closed;
            Effect::Leave { route }
        }
    }

    fn take_cancelled(&mut self, route: Ticket) -> Effect {
        self.op = Operation::Closed;
        let Scope::External(binding) = &self.saved.scope else { unreachable!() };
        Effect::ExternalCancelled { route, binding: Arc::clone(binding) }
    }

    fn take_return(&mut self, route: Ticket, reconciled: bool) -> Option<Effect> {
        let Operation::ReturnReady { route: original, .. } = &self.op else { return None };
        if !reconciled && *original != Some(route) {
            return None;
        }
        let Operation::ReturnReady { artifact, .. } = std::mem::replace(&mut self.op, Operation::Closed)
            else { unreachable!() };
        Some(Effect::ReturnToCaller { route, artifact })
    }

    fn stop(&mut self) -> Vec<Effect> {
        match &mut self.op {
            Operation::Picker(request) if !self.writes_paused => {
                let request = *request;
                self.held_picker = None;
                vec![Effect::StopPicker { request }, self.record_copy(request, CopyOutcome::CancelledBeforeWrite)]
            }
            Operation::Running { next: Continuation::StageCopy { .. }, stopping, .. }
            | Operation::CopyStageFailed { stopping, .. } => {
                *stopping = true;
                Vec::new()
            }
            Operation::Running { job, next: Continuation::Checkpoint(_) | Continuation::CopyWrite(_), stopping, }
                if !*stopping =>
            {
                *stopping = true;
                vec![Effect::CancelWorker { job: *job }]
            }
            _ => Vec::new(),
        }
    }

    fn retry(&mut self, route: Ticket) -> Option<Effect> {
        match std::mem::replace(&mut self.op, Operation::Idle) {
            Operation::CheckpointFailed { checkpoint, inspect: true } => Some(self.checkpoint(checkpoint, true)),
            Operation::CheckpointFailed { checkpoint, inspect: false } if !self.dirty() => {
                Some(self.checkpoint(checkpoint, true))
            }
            Operation::CheckpointFailed { inspect: false, .. } => {
                // Retry uses the latest live text, but never adopts a new base.
                self.issue = None;
                self.advance(Goal::Save)
            }
            Operation::CopyStageFailed { request, stopping } => {
                let effect = self.stage_copy(request, route);
                if let Operation::Running { stopping: stopped, .. } = &mut self.op {
                    *stopped = stopping;
                }
                Some(effect)
            }
            Operation::CopyReceiptFailed(request, outcome) => Some(self.record_copy(request, outcome)),
            Operation::ReturnFailed => Some(self.publish(None)),
            Operation::CloseFailed => Some(self.close(route)),
            op => { self.op = op; None }
        }
    }
}

impl Continuation {
    fn accepts(&self, completion: &Completion) -> bool {
        use Continuation::*;
        matches!((self, completion),
            (Checkpoint(_), Completion::Checkpoint(_))
            | (Inspect(_), Completion::CheckpointInspected(_))
            | (StageCopy { .. }, Completion::CopyStaged(_))
            | (CopyWrite(_), Completion::CopyWritten(_))
            | (CopyReceipt(..), Completion::CopyRecorded(_))
            | (ReviewCopy(_), Completion::CopyReviewed(_))
            | (Return(Some(_)), Completion::ReturnDeclined(_))
            | (Return(_), Completion::ReturnPublished(_))
            | (Close, Completion::ExternalClosed(_)))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn key(id: &str) -> DocumentKey {
        DocumentKey { authority: "provider".into(), document_id: id.into() }
    }

    fn scope() -> Scope {
        Scope::External(Arc::new(ReturnBinding {
            caller: "caller".into(), request_id: "request".into(), source_token: "source".into(),
            input_sha256: [7; 32], envelope_sha256: [8; 32], result_limit: SOURCE_LIMIT,
        }))
    }

    fn draft(scope: Scope) -> SavedDraft {
        SavedDraft {
            scope, id: "draft".into(), codec: Codec { bom: true, crlf: true },
            source: Arc::new(Source {
                display_name: "notes.md".into(), input_sha256: [7; 32],
                original: Some(key("original")), imported_from: Some(key("import")),
            }),
            revision: 4, seal: [4; 32], text: Arc::new("original\n".into()),
        }
    }

    fn owner(scope: Scope) -> (Drafts, Ticket) {
        let mut state = Drafts::from_saved(draft(scope.clone())).unwrap();
        let route = state.attach(&scope).unwrap();
        (state, route)
    }

    fn one(effects: Vec<Effect>) -> Effect {
        assert_eq!(effects.len(), 1);
        effects.into_iter().next().unwrap()
    }

    fn checkpoint(effect: Effect, revision: u64, text: &str) -> Ticket {
        let Effect::Checkpoint { job, base, text: payload, .. } = effect else { panic!("expected checkpoint") };
        assert_eq!(base.revision, revision);
        assert_eq!(base.seal, [revision as u8; 32]);
        assert_eq!(payload.as_str(), text);
        job
    }

    fn picker(state: &mut Drafts, route: Ticket) -> Ticket {
        let Effect::StageCopy { job, request, snapshot } = one(state.act(route, Action::SaveCopy))
            else { panic!("expected staged copy") };
        assert_eq!(snapshot.revision, 4);
        assert_eq!(state.complete(job, Completion::CopyStaged(Ok(()))), Some(
            Effect::PickNewDocument { route, request, suggested_name: "notes copy.md".into() }
        ));
        request
    }

    #[test]
    fn codec_round_trips_complete_utf8_and_rejects_malformed_or_oversized_edits() {
        let raw = b"\xef\xbb\xbfTitle \xf0\x9f\x92\xa1\r\nlast\r\n";
        let (codec, text) = Codec::decode(raw).unwrap();
        assert_eq!(text, "Title 💡\nlast\n");
        assert_eq!(codec.encode(&text).unwrap().as_slice(), raw);
        assert_eq!(codec.decode_recorded(raw).unwrap(), text);
        assert_eq!(Codec { bom: false, crlf: false }.decode_recorded(b"\xef\xbb\xbftext").unwrap(), "\u{feff}text");
        assert_eq!(codec.decode_recorded(b"\xef\xbb\xbfa\nb"), Err(TextError::InvalidCharacter));
        assert_eq!(Codec::decode(b"a\r\nb\n"), Err(TextError::MixedLineEndings));
        assert_eq!(Codec::decode(b"a\rb"), Err(TextError::InvalidCharacter));
        assert_eq!(Codec::decode(b"\xff\xfe"), Err(TextError::InvalidUtf8));
        assert_eq!(codec.encode("x\0"), Err(TextError::InvalidCharacter));
        let n = (SOURCE_LIMIT - 3) / 2;
        assert_eq!(codec.encoded_len(&"\n".repeat(n)), Ok(3 + n * 2));
        assert_eq!(codec.encoded_len(&"\n".repeat(n + 1)), Err(TextError::TooLarge));
    }

    #[test]
    fn late_checkpoint_keeps_live_undo_and_drains_before_leaving() {
        let (mut state, route) = owner(Scope::AppDraft);
        state.act(route, Action::Edit("intermediate".into()));
        let first = checkpoint(one(state.act(route, Action::SaveDraft)), 4, "intermediate");
        state.act(route, Action::Edit("original\n".into()));
        assert!(!state.dirty());
        assert!(state.act(route, Action::Back).is_empty());
        assert!(!state.can_edit());
        let second = checkpoint(state.complete(first, Completion::Checkpoint(Ok([5; 32]))).unwrap(),
            5, "original\n");
        assert_eq!(state.text(), "original\n");
        assert!(state.dirty());
        assert_eq!(state.complete(first, Completion::Checkpoint(Ok([5; 32]))), None);
        assert_eq!(state.complete(second, Completion::Checkpoint(Ok([6; 32]))), Some(Effect::Leave { route }));
        assert_eq!(state.phase(), Phase::Closed);
    }

    #[test]
    fn stopped_checkpoint_waits_for_receipt_and_retry_uses_latest_text_on_original_base() {
        let (mut state, route) = owner(Scope::AppDraft);
        state.act(route, Action::Edit("one".into()));
        let job = checkpoint(one(state.act(route, Action::SaveDraft)), 4, "one");
        assert_eq!(one(state.act(route, Action::Stop)), Effect::CancelWorker { job });
        assert_eq!(state.phase(), Phase::Stopping);
        assert!(state.act(route, Action::Retry).is_empty());
        state.act(route, Action::Edit("two".into()));
        assert_eq!(state.complete(job, Completion::Checkpoint(Err(Problem::NotPublished("disk".into())))), None);
        assert_eq!(state.phase(), Phase::Failed);
        assert_eq!(state.text(), "two");
        let retry = checkpoint(one(state.act(route, Action::Retry)), 4, "two");
        assert_ne!(job, retry);
        assert_eq!(state.complete(job, Completion::Checkpoint(Ok([5; 32]))), None);
        assert_eq!(state.complete(retry, Completion::Checkpoint(Ok([5; 32]))), None);
        assert!(!state.dirty());
    }

    #[test]
    fn uncertain_checkpoint_needs_exact_mutation_proof_not_matching_text() {
        let (mut state, route) = owner(Scope::AppDraft);
        state.act(route, Action::Edit("same".into()));
        let Effect::Checkpoint { job, mutation, .. } = one(state.act(route, Action::SaveDraft))
            else { panic!("expected checkpoint") };
        state.complete(job, Completion::Checkpoint(Err(Problem::Uncertain("receipt".into()))));
        let Effect::InspectCheckpoint { job, mutation: inspected, base, text } = one(state.act(route, Action::Retry))
            else { panic!("retry must inspect") };
        assert_eq!(inspected, mutation);
        assert_eq!(base.seal, [4; 32]);
        assert_eq!(text.as_str(), "same");
        assert_eq!(state.complete(job, Completion::CheckpointInspected(Ok(
            Recovery::Conflict("identical text, independent writer".into())
        ))), None);
        assert_eq!(state.saved().revision, 4);
        assert!(state.dirty());
        assert!(state.act(route, Action::SaveCopy).is_empty());
    }

    #[test]
    fn stopped_picker_ignores_late_grant_and_original_alias_never_reaches_writer() {
        let (mut state, route) = owner(Scope::AppDraft);
        let request = picker(&mut state, route);
        let effects = state.act(route, Action::Stop);
        assert!(matches!(&effects[..], [Effect::StopPicker { request: stopped }, Effect::RecordCopy {
            request: recorded, outcome: CopyOutcome::CancelledBeforeWrite, ..
        }] if *stopped == request && *recorded == request));
        let target = NewDocument { key: key("other"), picker_grant: "grant".into() };
        assert_eq!(state.picker_returned(request, Some(target.clone())), None);
        let Effect::RecordCopy { job, .. } = &effects[1] else { unreachable!() };
        state.complete(*job, Completion::CopyRecorded(Ok(())));
        let next_request = picker(&mut state, route);
        assert_ne!(request, next_request);
        assert_eq!(state.picker_returned(request, Some(target)), None);
        assert!(matches!(state.picker_returned(next_request, Some(NewDocument {
            key: key("import"), picker_grant: "alias spelling".into()
        })), Some(Effect::RecordCopy { outcome: CopyOutcome::RejectedDestination, .. })));
    }

    #[test]
    fn copy_is_pinned_and_receipt_retry_does_not_repeat_output() {
        let (mut state, route) = owner(Scope::AppDraft);
        let request = picker(&mut state, route);
        state.act(route, Action::Edit("newer".into()));
        let Some(Effect::WriteNewCopy { job, snapshot, .. }) = state.picker_returned(request, Some(
            NewDocument { key: key("new"), picker_grant: "grant".into() }
        )) else { panic!("expected write") };
        assert_eq!(snapshot.text.as_str(), "original\n");
        assert_eq!(one(state.act(route, Action::Stop)), Effect::CancelWorker { job });
        let Some(Effect::RecordCopy { job, outcome, .. }) = state.complete(job, Completion::CopyWritten(
            CopyWrite::Failed("provider failed while stopping".into())
        )) else { panic!("expected receipt") };
        assert!(matches!(outcome, CopyOutcome::Failed(_)));
        state.complete(job, Completion::CopyRecorded(Err(Problem::NotPublished("disk".into()))));
        assert!(state.act(route, Action::SaveCopy).is_empty());
        let Effect::RecordCopy { job, outcome: retry, .. } = one(state.act(route, Action::Retry))
            else { panic!("retry must record only") };
        assert_eq!(retry, outcome);
        state.complete(job, Completion::CopyRecorded(Ok(())));
        assert_eq!(state.last_copy(), Some(&outcome));
        assert!(state.dirty());
        assert_eq!(state.text(), "newer");
    }

    #[test]
    fn return_flushes_freezes_and_requires_explicit_reconciliation_after_reattachment() {
        let (mut state, route) = owner(scope());
        assert!(state.act(route, Action::SaveCopy).is_empty());
        state.act(route, Action::Edit("changed\n".into()));
        let job = checkpoint(one(state.act(route, Action::ReturnEdits)), 4, "changed\n");
        assert!(state.act(route, Action::Edit("late IME".into())).is_empty());
        assert_eq!(state.text(), "changed\n");
        let Some(Effect::PublishReturn { job, snapshot }) = state.complete(job, Completion::Checkpoint(Ok([5; 32])))
            else { panic!("expected publication after checkpoint") };
        assert_eq!(snapshot.revision, 5);
        assert_eq!(snapshot.codec.encode(&snapshot.text).unwrap().as_slice(), b"\xef\xbb\xbfchanged\r\n");
        assert!(state.act(route, Action::Back).is_empty());
        assert!(state.act(route, Action::Stop).is_empty());
        state.detach(route);
        assert_eq!(state.attach(&Scope::AppDraft), None);
        let replacement = state.attach(&scope()).unwrap();
        let artifact = ReturnArtifact("durable".into());
        assert_eq!(state.complete(job, Completion::ReturnPublished(Ok(artifact.clone()))), None);
        assert!(state.act(route, Action::TakePublishedReturn).is_empty());
        assert!(state.act(replacement, Action::TakePublishedReturn).is_empty());
        assert_eq!(one(state.act(replacement, Action::TakeReconciledReturn)),
            Effect::ReturnToCaller { route: replacement, artifact });
        assert!(state.act(replacement, Action::TakeReconciledReturn).is_empty());
    }

    #[test]
    fn return_retry_reconciles_frozen_publication_and_back_does_not_deliver() {
        let (mut state, route) = owner(scope());
        let Effect::PublishReturn { job, snapshot } = one(state.act(route, Action::ReturnEdits))
            else { panic!("expected publication") };
        state.complete(job, Completion::ReturnPublished(Err(Problem::Uncertain("sync".into()))));
        assert!(!state.can_edit());
        assert!(state.act(route, Action::ReturnEdits).is_empty());
        let Effect::ReconcileReturn { job, snapshot: recovered } = one(state.act(route, Action::Retry))
            else { panic!("retry must reconcile") };
        assert_eq!(recovered, snapshot);
        state.complete(job, Completion::ReturnPublished(Ok(ReturnArtifact("receipt".into()))));
        assert!(matches!(one(state.act(route, Action::Back)), Effect::ReturnAbandoned { .. }));
        assert!(state.act(route, Action::TakeReconciledReturn).is_empty());
    }
    #[test]
    fn restored_copy_only_records_uncertainty_then_waits_for_review() {
        let (mut state, route) = owner(Scope::AppDraft);
        let snapshot = state.saved().clone();
        let restored = state.resume_copy("journal".into(), snapshot, RetainedCopy::WriterLost).unwrap();
        assert_eq!(restored.journal_id.as_ref(), "journal");
        let Some(Effect::RecordCopy { job, request, outcome: CopyOutcome::Unknown(_) }) = restored.next
            else { panic!("dead writer must not resume") };
        assert_eq!(request, restored.request);
        state.complete(job, Completion::CopyRecorded(Ok(())));
        assert!(state.act(route, Action::SaveCopy).is_empty());
        let Effect::ReviewCopy { job, request } = one(state.act(route, Action::AcknowledgeUnknownCopy))
            else { panic!("review must be recorded") };
        assert_eq!(request, restored.request);
        state.complete(job, Completion::CopyReviewed(Ok(())));
        assert_eq!(state.phase(), Phase::Ready);
    }

    #[test]
    fn return_declined_before_acceptance_unfreezes_editor_without_publishing() {
        let (mut state, route) = owner(scope());
        let Effect::PublishReturn { job, .. } = one(state.act(route, Action::ReturnEdits))
            else { panic!("expected handoff") };
        state.complete(job, Completion::ReturnDeclined(Problem::Worker("Not accepted".into())));
        assert!(state.can_edit());
        assert!(state.act(route, Action::Retry).is_empty());
        assert!(matches!(one(state.act(route, Action::ReturnEdits)), Effect::PublishReturn { .. }));
        assert!(state.complete(job, Completion::ReturnPublished(Ok(ReturnArtifact("late".into())))).is_none());
    }

    #[test]
    fn picker_held_during_recovery_needs_explicit_continuation() {
        let (mut state, route) = owner(Scope::AppDraft);
        let request = picker(&mut state, route);
        state.pause_writes();
        let picked = NewDocument { key: key("new"), picker_grant: "first".into() };
        assert!(state.picker_returned(request, Some(picked.clone())).is_none());
        assert!(state.has_held_picker());
        assert!(state.act(route, Action::ContinuePicker).is_empty());
        state.resume_writes();
        assert!(state.picker_returned(request, None).is_none());
        assert!(matches!(one(state.act(route, Action::ContinuePicker)),
            Effect::WriteNewCopy { destination, .. } if destination == picked));
    }

    #[test]
    fn close_receipt_survives_missing_route_without_returning_edits() {
        let (mut state, route) = owner(scope());
        let Effect::CloseExternal { job, binding } = one(state.act(route, Action::Back))
            else { panic!("expected close") };
        state.detach(route);
        assert!(state.complete(job, Completion::ExternalClosed(Ok(()))).is_none());
        assert_eq!(state.phase(), Phase::CancelledReady);
        let replacement = state.attach(&scope()).unwrap();
        assert!(state.act(replacement, Action::TakeReconciledReturn).is_empty());
        assert_eq!(one(state.act(replacement, Action::TakeCancelled)),
            Effect::ExternalCancelled { route: replacement, binding });
        assert!(state.act(replacement, Action::TakeCancelled).is_empty());
    }

}
