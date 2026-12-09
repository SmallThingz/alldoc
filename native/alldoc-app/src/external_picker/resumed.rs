//! Admission to the original bounded worker, never a picker or startup worker.
use super::*;
use native_ui::android::{DocumentFlowGuard, DocumentResumeProof, DocumentVisit, FlowAdmissionError,
    ResumedDocumentAttempt, ResumedDocumentFlowJob};
use super::publication::ResumeState;

/// Worker-safe projection only. The receiving Activity/editor owner is never here.
#[derive(Clone)]
pub(crate) struct Resources {
    #[cfg(feature = "external-pdf-reader")]
    pub(crate) pdf: Option<Arc<PdfService>>,
    #[cfg(feature = "external-pdf-owned-input")]
    pub(crate) producer: Option<Arc<pdf_owned_input::Producer>>,
}

/// Returned only from the original attempt.finish claim closure. Both fields
/// roll back on Drop if that callback reenters and withdraws the admission.
struct Reservation {
    slot: Slot,
    #[cfg(feature = "external-pdf-zoom")]
    interest: zoom_capacity::Interest,
}
impl Reservation {
    fn claim(wake: &ServiceWake) -> Option<Self> {
        #[cfg(feature = "external-pdf-zoom")]
        { let (slot, interest) = Slot::claim(wake)?; Some(Self { slot, interest }) }
        #[cfg(not(feature = "external-pdf-zoom"))]
        { let _ = wake; Some(Self { slot: Slot::claim().ok()? }) }
    }
}

pub(super) struct Fence { proof: DocumentResumeProof, state: ResumeState }
impl Fence {
    fn new(proof: DocumentResumeProof) -> Self { Self { proof, state: ResumeState::default() } }
    pub(super) fn current(&self) -> bool { self.state.current(|| self.proof.live()) }
    fn pending(&self, visit: &DocumentVisit) -> bool { self.state.pending() && self.proof.matches(visit) }
    fn install(&self, visit: &DocumentVisit) -> bool { self.proof.matches(visit) && self.state.install() }
}

pub(super) struct Scope {
    _guard: DocumentFlowGuard,
    pub(super) fence: Arc<Fence>,
    visit: Option<DocumentVisit>,
}
impl Drop for Scope {
    fn drop(&mut self) { self.fence.state.retire(); }
}

impl Flow {
    /// Current Home admission failure, not a live capability or retryable offer.
    /// Stale is deliberately not represented as a new error over another route.
    pub(crate) fn failed_admission(error: FlowAdmissionError) -> Option<Self> {
        let message = match error {
            FlowAdmissionError::Stale => return None,
            FlowAdmissionError::Unavailable => UNAVAILABLE,
            FlowAdmissionError::Refused => BUSY,
        };
        Some(Self(Err(OpenFailure::new(message))))
    }
    pub(crate) fn unsupported_admission() -> Self {
        Self(Err(OpenFailure::new("This incoming document is not supported.")))
    }
    /// Caller must own the actual matching ManagedDecision/editor request, not
    /// derive accepted from attachment, drawing or a result wake. consume is
    /// that exact request's compare-and-consume; denial still consumes only its
    /// current occurrence. No URI deduplication or reconstructed capability.
    /// Return the original proof even on a current worker-start failure so the
    /// Shell can gate that error against the retained editor/visit as well.
    pub(crate) fn from_attempt(attempt: ResumedDocumentAttempt<Resources>, visit: &DocumentVisit,
        accepted: bool, consume: impl FnOnce() -> bool)
        -> Result<Option<(Self, DocumentResumeProof)>, FlowAdmissionError> {
        let proof = attempt.proof();
        let uri = String::from_utf16(attempt.uri().as_utf16()).ok().and_then(|text| ContentUri::parse(&text));
        // Unsupported receipt metadata refuses without claiming a slot or I/O.
        let result = attempt.finish(visit, accepted && uri.is_some(), consume, Reservation::claim)?;
        Ok(result.map(|(reservation, guard, job)| {
            let flow = Self(Live::from_admitted(reservation, guard, job, proof.clone(), uri.unwrap())
                .map_err(OpenFailure::new));
            (flow, proof)
        }))
    }
    /// Check the live pending flow alongside the exact Kotlin LeaveRequest.
    /// An OpenFailure has already retired Live: gate it with the separately
    /// returned original proof and editor identity, never infer current from a wake.
    pub(crate) fn incoming_current(&self, visit: &DocumentVisit) -> bool {
        self.0.as_ref().ok().and_then(|live| live.incoming.as_ref())
            .is_some_and(|scope| scope.fence.pending(visit))
    }
    /// Keep selecting the installed visit so ordinary PDF/zoom wake leases survive.
    pub(crate) fn incoming_visit(&self) -> Option<&DocumentVisit> {
        self.0.as_ref().ok()?.incoming.as_ref()?.visit.as_ref()
    }
    /// Only after the UI has checked its matching final reader/page result and
    /// settled editor identity. Preserve this SAME visit for PDF/zoom wakes.
    /// Failure returns ownership; it cannot silently retire a caller's visit.
    pub(crate) fn install_incoming(&mut self, visit: DocumentVisit) -> Result<(), DocumentVisit> {
        let Some(scope) = self.0.as_mut().ok().and_then(|live| live.incoming.as_mut()) else { return Err(visit); };
        if !scope.fence.install(&visit) { return Err(visit); }
        scope.visit = Some(visit);
        Ok(())
    }
}

#[cfg(test)]
mod admission_failure_tests {
    use super::*;
    #[test]
    fn current_admission_failures_keep_the_existing_failure_representation() {
        for (error, message) in [(FlowAdmissionError::Unavailable, UNAVAILABLE),
            (FlowAdmissionError::Refused, BUSY)] {
            let mut flow = Flow::failed_admission(error).unwrap();
            assert_eq!(flow.failure().unwrap().message(), message);
            assert!(matches!(flow.ready(), Progress::None)); // never an implicit retry/open
            assert!(flow.take_recent_success().is_none());
        }
        let mut unsupported = Flow::unsupported_admission();
        assert!(unsupported.failure().is_some());
        assert!(matches!(unsupported.ready(), Progress::None));
        assert!(unsupported.incoming_visit().is_none());
        assert!(Flow::failed_admission(FlowAdmissionError::Stale).is_none());
    }
}

impl Flow {
    /// Stock cancels this internal open when Back leaves the loading reader. Retire its
    /// Back owner as soon as this ticket stops opening/parsing, including on failure.
    pub(crate) fn indexed_loading_back(&self) -> Option<std::num::NonZeroU32> {
        let live = self.0.as_ref().ok()?;
        let Recent::Indexed { ticket, back, .. } = &live.recent else { return None; };
        match &live.phase {
            Phase::Opening(current) | Phase::Parsing(current) if current == ticket => *back,
            _ => None,
        }
    }

    /// Called only from a real Library row activation in the original registration.
    pub(crate) fn indexed(row: crate::managed_editor::IndexedInput, resources: Resources, wake: &ServiceWake) -> Self {
        let open = || {
            let reservation = Reservation::claim(wake).ok_or(BUSY)?;
            let mut owner = PlatformOwner::new().map_err(|_| UNAVAILABLE)?;
            let effect = owner.request(Command::OpenIndexedRow).map_err(|_| UNAVAILABLE)?;
            let Some((ticket, Command::OpenIndexedRow)) = owner.dispatch(effect) else { return Err(UNAVAILABLE); };
            let row = Arc::new(row);
            Live::launch_reserved(reservation, wake, resources, owner, ticket, None,
                Recent::Indexed { ticket, row: row.clone(), back: crate::platform_contract::new_back_owner() },
                Work::Indexed(ticket, row))
        };
        Self(open().map_err(OpenFailure::returning_home))
    }
}

impl Live {
    fn from_admitted(reservation: Reservation, guard: DocumentFlowGuard,
        job: ResumedDocumentFlowJob<Resources>, proof: DocumentResumeProof, uri: ContentUri) -> Result<Self, &'static str> {
        let scope = Scope { _guard: guard, fence: Arc::new(Fence::new(proof)), visit: None };
        if !scope.fence.current() { return Err(UNAVAILABLE); }
        let mut owner = PlatformOwner::new().map_err(|_| UNAVAILABLE)?;
        // Pure app ticket accounting. Only job.work, not this URI text or Command,
        // opens the actual original input on the selected worker.
        let effect = owner.request(Command::OpenRead(uri)).map_err(|_| UNAVAILABLE)?;
        let Some((ticket, Command::OpenRead(uri))) = owner.dispatch(effect) else { return Err(UNAVAILABLE); };
        let ResumedDocumentFlowJob { permit, work: input, ready, resources } = job;
        Self::launch_reserved(reservation, &ready, resources, owner, ticket, Some(scope), Recent::Done,
            Work::Resumed(ticket, uri, permit, input))
    }

    fn launch_reserved(reservation: Reservation, wake: &ServiceWake, resources: Resources, owner: PlatformOwner,
        ticket: Ticket, incoming: Option<Scope>, recent: Recent, first: Work) -> Result<Self, &'static str> {
        let Reservation { slot, #[cfg(feature = "external-pdf-zoom")] interest } = reservation;
        let (stop, work, replies) = start_worker(slot, wake,
            #[cfg(feature = "external-pdf-reader")] resources.pdf,
            #[cfg(feature = "external-pdf-owned-input")] resources.producer,
            incoming.as_ref().map(|scope| scope.fence.clone()))?;
        #[cfg(not(feature = "external-pdf-reader"))]
        let _ = resources;
        let live = Self {
            #[cfg(feature = "external-pdf-zoom")]
            zoom: zoom_route::ZoomRoute::with_interest(interest),
            incoming, recent, owner, phase: Phase::Opening(ticket), stop, work, replies,
        };
        if live.incoming.as_ref().is_some_and(|scope| !scope.fence.current()) { return Err(UNAVAILABLE); }
        live.work.try_send(first).map_err(|_| UNAVAILABLE)?;
        Ok(live)
    }
}
