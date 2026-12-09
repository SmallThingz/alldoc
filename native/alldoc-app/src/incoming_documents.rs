//! Home/cold bootstrap and mounted-editor callbacks on the one Activity runner.
//! No binding-time worker, URI deduplication, fabricated leave, or picker action.
use crate::{Shell, Route, external_picker::{self, Flow, Progress, RecentSuccess, resumed::Resources}};
use native_ui::{android::{DocumentVisit, DocumentResumeProof, ResumedDocumentEvent}, app::AppChanges};

#[derive(Default)]
pub(crate) struct HomeInput {
    visit: DocumentVisit,
    pending: Option<DocumentResumeProof>,
}

impl Shell {
    pub(crate) fn document_visit(&self) -> Option<&DocumentVisit> {
        match &self.route {
            Route::Home(scene) if self.home.owns(scene) => self.home_input.as_ref().map(|p| &p.visit),
            Route::ManagedEditor(scene) => scene.document_visit(),
            Route::External(flow) => flow.incoming_visit().or_else(|| self.home_input.as_ref()
                .filter(|p| p.pending.is_some()).map(|p| &p.visit)),
            _ => None, // no request is silently reassigned to a later visit
        }
    }

    /// Navigation/close drops only this route's selection. A Home redraw or an
    /// admitted Home job keeps its original owned visit; Back creates a fresh one.
    pub(crate) fn sync_home_input(&mut self) {
        if self.current_search().is_none() { self.library_search = None; }
        let keep = matches!(self.route, Route::Home(_)) ||
            matches!(self.route, Route::External(_)) && self.home_input.as_ref()
                .is_some_and(|p| p.pending.is_some());
        if !keep { self.home_input = None; }
    }

    pub(crate) fn receive_document(&mut self, event: ResumedDocumentEvent<Resources>) -> AppChanges {
        if matches!(self.route, Route::ManagedEditor(_)) { return self.receive_editor_document(event); }
        match event {
            ResumedDocumentEvent::Ready(attempt) => {
                let Some(visit) = self.document_visit() else { return AppChanges::NONE; };
                if !attempt.is_current(visit) { return AppChanges::NONE; }
                let home = matches!(&self.route, Route::Home(scene) if self.home.owns(scene)) ||
                    matches!(self.route, Route::External(_)) && self.home_input.as_ref()
                        .is_some_and(|p| p.pending.is_some());
                if !home {
                    // Already installed PDF/other selected destinations are not
                    // Home or an editor leave. Explicit denial consumes this input
                    // without disturbing the installed reader or invoking a picker.
                    let _ = attempt.finish(visit, false, || true, |_| None::<()>);
                    return AppChanges::NONE;
                }
                let result = Flow::from_attempt(attempt, visit, true, || true);
                let (flow, proof) = match result {
                    Ok(Some((flow, proof))) => (flow, Some(proof)),
                    Ok(None) => (Flow::unsupported_admission(), None),
                    Err(error) => match Flow::failed_admission(error) {
                        Some(flow) => (flow, None),
                        None => return if self.keep_home_input_current() { AppChanges::NONE } else { AppChanges::ALL },
                    },
                };
                // finish consumed the exact occurrence before any claim. Even
                // capacity/bind/start/enqueue failure mounts the original failure
                // representation; it never replays the offer or leaves Home silent.
                self.home_input.as_mut().unwrap().pending = proof;
                #[cfg(feature = "external-pdf-zoom")]
                let flow = {
                    let mut flow = flow;
                    if let Some((_, wake)) = &self.editor {
                        flow.attach_zoom(std::rc::Rc::clone(&self.zoom_gate), wake.clone());
                    }
                    flow
                };
                // A new intent can reach this pump while the Library edit's result wake
                // is still queued. Commit that visit's text before navigation retires its
                // field and selection. A stale offer above must not drain Home's inbox.
                self.take_search_text();
                self.route = Route::External(flow);
                // A start failure has no guaranteed future wake. Apply exactly
                // this result now, with the same proof check as asynchronous ready.
                self.ready_external();
                self.sync_home_input();
                self.sync_home_drafts();
                AppChanges::ALL
            }
            ResumedDocumentEvent::Withdrawn { occurrence, attempt } => {
                let same = self.home_input.as_ref().and_then(|p| p.pending.as_ref())
                    .is_some_and(|p| p.occurrence() == occurrence && p.attempt() == attempt);
                if !same { return AppChanges::NONE; }
                self.show_home(); // drops A only, never joins its blocked provider
                self.sync_home_drafts();
                AppChanges::ALL
            }
            ResumedDocumentEvent::ManagedDecision { .. } => AppChanges::NONE,
        }
    }

    pub(crate) fn keep_home_input_current(&mut self) -> bool {
        let stale = self.home_input.as_ref().is_some_and(|p|
            p.pending.as_ref().is_some_and(|proof| !proof.matches(&p.visit)));
        if !stale { return true; }
        self.show_home();
        self.sync_home_drafts();
        false
    }

    /// Called after the original phase/ticket mailbox acceptance, before any
    /// reader/error/Recents UI publication. Only a final PDF retains the worker.
    pub(crate) fn finish_home_input(&mut self, progress: &Progress, success: Option<&RecentSuccess>) -> bool {
        if !self.keep_home_input_current() { return false; }
        if !self.home_input.as_ref().is_some_and(|p| p.pending.is_some()) { return true; }
        let Route::External(flow) = &mut self.route else { return false; };
        let failure = flow.failure().is_some();
        let terminal = match progress {
            Progress::Open(_) => true,
            #[cfg(all(feature = "external-pdf-reader", not(feature = "external-pdf-page")))]
            Progress::Pdf(_) => true,
            _ => failure,
        };
        #[cfg(feature = "external-pdf-page")]
        let page = success.is_some_and(|s| s.kind == external_picker::RecentKind::OriginalPdfPage)
            || flow.pdf_failure_visible();
        #[cfg(not(feature = "external-pdf-page"))]
        let page = { let _ = success; false };
        if !terminal && !page { return true; }
        let owner = self.home_input.take().unwrap();
        if page && !failure && flow.install_incoming(owner.visit).is_err() {
            self.show_home();
            self.sync_home_drafts();
            return false;
        }
        true // semantic/error result is current; no replay or result-wake authority
    }
}
