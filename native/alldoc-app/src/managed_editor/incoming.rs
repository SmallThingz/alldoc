//! Same mounted editor, original leave ticket and original document worker.
//! The frame remains installed while leave/checkpoint/provider work is pending.
use super::{Scene, Progress};
use super::super::window::{LeaveRequest, AdmissionFailure};
use crate::external_picker::{self, Flow, resumed::Resources};
use native_ui::{android::{DocumentResumeProof, DocumentVisit, MountError,
    ResumedDocumentAttempt, ResumedDocumentEvent, FlowAdmissionError}, app::{WindowConfiguration, WindowMetrics}};

type Attempt = ResumedDocumentAttempt<Resources>;

pub(super) enum Pending {
    Leaving(Leaving),
    Opening { flow: Flow, proof: DocumentResumeProof, leave: LeaveRequest },
}
pub(super) struct Leaving {
    attempt: Option<Attempt>,
    leave: Option<LeaveRequest>,
}
impl Drop for Leaving {
    fn drop(&mut self) {
        // Cancel the shared callback first. Closing the exact Kotlin waiter can
        // synchronously answer false; that must not admit or clear a successor.
        if let Some(attempt) = &self.attempt { attempt.cancel_managed_leave(); }
    }
}
impl Pending {
    fn withdrawn(&self, occurrence: u64, attempt: u64) -> bool {
        let proof = match self {
            Self::Leaving(p) => match &p.attempt { Some(a) => a.proof(), None => return false },
            Self::Opening { proof, .. } => proof.clone(),
        };
        // Withdrawn is dispatched by this one Activity runner, not a global inbox.
        proof.occurrence() == occurrence && proof.attempt() == attempt
    }
}

fn refuse(attempt: Attempt, visit: &DocumentVisit) {
    // A current denial spends only its own occurrence, with no resource claim.
    // A stale finish cannot consume a replacement. No picker or retry follows.
    attempt.cancel_managed_leave();
    let _ = attempt.finish(visit, false, || true, |_| None::<()>);
}

fn current(proof: &DocumentResumeProof, leave: &LeaveRequest, visit: &DocumentVisit) -> bool {
    proof.matches(visit) && leave.publication_current().unwrap_or(false) && proof.matches(visit)
}

enum Destination {
    Reader(crate::reading_scene::Reader),
    #[cfg(all(feature = "external-pdf-reader", not(feature = "external-pdf-page")))]
    Pdf(external_picker::Page),
    Flow,
}

/// Own the exact fence and waiter until Shell installs the destination. Dropping
/// the waiter before that final gate could reenter the model and invalidate the
/// result after it was checked. A proposal is not itself an installed reader.
pub(crate) struct Transition {
    destination: Destination,
    flow: Flow,
    proof: DocumentResumeProof,
    leave: LeaveRequest,
    success: Option<external_picker::RecentSuccess>,
}
impl Transition {
    pub(crate) fn install(self, shell: &mut crate::Shell) -> native_ui::app::AppChanges {
        use native_ui::app::AppChanges;
        let Self { destination, flow, proof, leave, success } = self;
        let crate::Route::ManagedEditor(scene) = &mut shell.route else { return AppChanges::NONE; };
        if !current(&proof, &leave, &scene.visit) { return AppChanges::NONE; }
        let mut flow = Some(flow); // retire a semantic flow only after the route was installed
        let route = match destination {
            Destination::Reader(reader) => crate::Route::Reader(reader),
            #[cfg(all(feature = "external-pdf-reader", not(feature = "external-pdf-page")))]
            Destination::Pdf(page) => crate::Route::Pdf(page),
            Destination::Flow => {
                let live = flow.as_mut().unwrap();
                #[cfg(feature = "external-pdf-zoom")]
                if let Some((_, wake)) = &shell.editor {
                    // Same initializer/registration as this editor; never an activation.
                    live.attach_zoom(std::rc::Rc::clone(&shell.zoom_gate), wake.clone());
                }
                if live.failure().is_none() {
                    let visit = std::mem::take(&mut scene.visit);
                    if let Err(visit) = live.install_incoming(visit) {
                        scene.visit = visit;
                        return AppChanges::NONE;
                    }
                }
                crate::Route::External(flow.take().unwrap())
            }
        };
        // No external call between the last gate and this actual route install.
        // Its old frame/model can now retire without lending approval to another input.
        shell.route = route;
        if let Some(success) = success { shell.remember_external(success); }
        // leave, proof and any semantic worker remain owned until after installation.
        AppChanges::ALL
    }
}

impl Scene {
    /// Selection is not admission. Ready still requires the actual live mount;
    /// the same visit survives resizing and this one accepted destination only.
    pub(crate) fn document_visit(&self) -> Option<&DocumentVisit> {
        (self.is_ready() && self.mount.borrow().is_some()).then_some(&self.visit)
    }

    pub(crate) fn receive_document(&mut self, event: ResumedDocumentEvent<Resources>,
        metrics: WindowMetrics, configuration: Option<WindowConfiguration>) -> Progress {
        match event {
            ResumedDocumentEvent::Withdrawn { occurrence, attempt } => {
                if self.incoming.as_ref().is_some_and(|p| p.withdrawn(occurrence, attempt)) {
                    self.incoming = None; // preserve the mounted editor and any accepted write
                }
            }
            ResumedDocumentEvent::Ready(attempt) => self.request_incoming(attempt),
            ResumedDocumentEvent::ManagedDecision { proof, accepted } => {
                // Compare immutable shared identity BEFORE taking the old slot.
                // Late A (even same URI/counters from a different registration)
                // cannot consume B or withdraw its editor waiter.
                let owns = matches!(&self.incoming, Some(Pending::Leaving(p))
                    if p.attempt.as_ref().is_some_and(|a|
                        a.owns_managed_decision(&proof) && a.is_current(&self.visit)));
                if !owns { return Progress::None; }
                let Some(Pending::Leaving(mut pending)) = self.incoming.take() else { unreachable!() };
                let attempt = pending.attempt.take().unwrap();
                // Retirement of the callback grants nothing. The exact editor
                // compare-and-consume below is still required on accepted leave.
                attempt.cancel_managed_leave();
                if !accepted || !self.is_ready() {
                    refuse(attempt, &self.visit);
                    return Progress::None;
                }
                let Some(mut leave) = pending.leave.take() else {
                    refuse(attempt, &self.visit);
                    return Progress::None;
                };
                match Flow::from_attempt(attempt, &self.visit, true, || leave.consume().unwrap_or(false)) {
                    Ok(Some((flow, proof))) => {
                        self.incoming = Some(Pending::Opening { flow, proof, leave });
                    }
                    // Keep the exact editor; no retry or navigation on failed admission.
                    // finish intentionally revoked its proof, so this is notice-only,
                    // guarded again by the consumed Kotlin ticket/model/resumed epoch.
                    Ok(None) => {
                        let _ = leave.report_admission_failure(AdmissionFailure::Unsupported);
                        return Progress::None;
                    }
                    Err(FlowAdmissionError::Refused) => {
                        let _ = leave.report_admission_failure(AdmissionFailure::Busy);
                        return Progress::None;
                    }
                    Err(FlowAdmissionError::Unavailable) => {
                        let _ = leave.report_admission_failure(AdmissionFailure::Unavailable);
                        return Progress::None;
                    }
                    Err(FlowAdmissionError::Stale) => return Progress::None,
                }
            }
        }
        // Worker-start/enqueue failure may have no future wake. Handle that exact
        // current failure now, through the same result gate and existing UI.
        self.ready_incoming(metrics, configuration).unwrap_or(Progress::None)
    }

    fn request_incoming(&mut self, attempt: Attempt) {
        if !attempt.is_current(&self.visit) { return; }
        // A genuine newer occurrence retires A, not its accepted checkpoint write.
        self.incoming = None;
        let mounted = self.is_ready() && self.mount.get_mut().as_ref()
            .is_some_and(|mount| mount.is_current().unwrap_or(false));
        if !mounted { refuse(attempt, &self.visit); return; }
        self.incoming = Some(Pending::Leaving(Leaving { attempt: Some(attempt), leave: None }));
        let Some(Pending::Leaving(pending)) = &mut self.incoming else { unreachable!() };
        let attempt = pending.attempt.as_ref().unwrap();
        let proof = attempt.proof();
        let mount = self.mount.get_mut().as_ref().unwrap();
        let installed = attempt.request_managed_leave(&self.visit, |env, activity, slot, reply| {
            pending.leave = mount.request_leave(env, activity, slot, reply, move || proof.live())
                .map_err(MountError::Jni)?;
            // Retain exact attempt AND exact request before synchronous completion.
            match &mut pending.leave {
                Some(leave) => leave.start().map_err(MountError::Jni),
                None => Ok(false),
            }
        });
        if !matches!(installed, Ok(true)) {
            let Some(Pending::Leaving(mut pending)) = self.incoming.take() else { unreachable!() };
            refuse(pending.attempt.take().unwrap(), &self.visit);
        }
    }

    pub(super) fn ready_incoming(&mut self, metrics: WindowMetrics,
        configuration: Option<WindowConfiguration>) -> Option<Progress> {
        let Some(Pending::Opening { flow, proof, leave }) = &mut self.incoming else { return None; };
        if !current(proof, leave, &self.visit) {
            self.incoming = None;
            return None;
        }
        #[cfg(feature = "external-pdf-page")]
        let progress = {
            let bounds = metrics.bounds();
            #[cfg(feature = "external-pdf-zoom")]
            flow.zoom_geometry(bounds, crate::zoom_scales(configuration));
            flow.ready_at(bounds.right, bounds.bottom, (crate::density(configuration), crate::font_scale(configuration)),
                crate::pdf_system_dark(configuration))
        };
        #[cfg(not(feature = "external-pdf-page"))]
        let progress = { let _ = (metrics, configuration); flow.ready() };
        // File, parse error, worker failure and page publication all cross the
        // same actual editor/session/admission/authority + attempt gate.
        if !current(proof, leave, &self.visit) {
            self.incoming = None;
            return None;
        }
        let success = flow.take_recent_success();
        let failure = flow.failure().is_some();
        #[cfg(feature = "external-pdf-page")]
        let page = success.as_ref().is_some_and(|s| s.kind == external_picker::RecentKind::OriginalPdfPage)
            || flow.pdf_failure_visible();
        #[cfg(not(feature = "external-pdf-page"))]
        let page = false;
        let destination = match progress {
            external_picker::Progress::Open(reader) => Some(Destination::Reader(reader)),
            #[cfg(all(feature = "external-pdf-reader", not(feature = "external-pdf-page")))]
            external_picker::Progress::Pdf(page) => Some(Destination::Pdf(page)),
            _ if failure || page => Some(Destination::Flow),
            _ => None,
        };
        let destination = destination?; // keep real editor mounted while loading
        let Some(Pending::Opening { flow, proof, leave }) = self.incoming.take() else { unreachable!() };
        Some(Progress::Incoming(Transition { destination, flow, proof, leave, success }))
    }
}
