//! The standalone Home -> retained drafts route, not a second Reader or editor.
use super::{Editor, EditorMount, PreparedDrafts, PreparationStatus};
use native_ui::{android::{ActivityHost, DocumentVisit, MountError, ServiceWake}, app::Frame};
use std::cell::RefCell;
#[path = "incoming.rs"]
mod incoming;

pub(crate) enum Progress {
    None, Changed, Back,
    Incoming(incoming::Transition),
}
pub(crate) struct Scene {
    visit: DocumentVisit,
    prepared: Option<PreparedDrafts>,
    phase: PreparationStatus,
    mount: RefCell<Option<EditorMount>>,
    incoming: Option<incoming::Pending>,
}
impl Scene {
    pub(crate) fn open(editor: &Editor, wake: &ServiceWake) -> Self {
        let wake = wake.clone();
        let prepared = editor.prepare_drafts(move || wake.wake().is_ok()).ok().flatten();
        let phase = if prepared.is_some() { PreparationStatus::Loading } else { PreparationStatus::Failed };
        Self { visit: DocumentVisit::default(), prepared, phase, mount: RefCell::new(None), incoming: None }
    }
    pub(crate) fn ready(&mut self, metrics: native_ui::app::WindowMetrics,
        configuration: Option<native_ui::app::WindowConfiguration>) -> Progress {
        if self.phase == PreparationStatus::Failed { return Progress::None; }
        if let Some(mount) = self.mount.get_mut() {
            // Failed/stale Back never replaces the editor or a newer result.
            if mount.take_back().unwrap_or(false) { return Progress::Back; }
            if matches!(mount.is_current(), Ok(false)) && self.phase != PreparationStatus::Failed {
                self.incoming = None; // withdraw only this mount's callback/worker; never join
                self.phase = PreparationStatus::Failed;
                return Progress::Changed; // physically retired; never remount under this visit
            }
        }
        if let Some(progress) = self.ready_incoming(metrics, configuration) { return progress; }
        let Some(prepared) = &self.prepared else { return Progress::None; };
        let next = match prepared.ready() {
            Ok(Some(next)) => next,
            Ok(None) => return Progress::None,
            Err(_) if self.mount.get_mut().is_some() => return Progress::None,
            Err(_) => PreparationStatus::Failed,
        };
        if self.phase == next { return Progress::None; }
        self.phase = next;
        Progress::Changed
    }
    pub(crate) fn is_ready(&self) -> bool { self.phase == PreparationStatus::Ready }
    pub(crate) fn message(&self) -> &'static str {
        if self.phase == PreparationStatus::Loading { "Preparing drafts…" }
        else { "The editor could not be prepared. Your draft has not been discarded." }
    }
    pub(crate) fn view(&self, frame: Frame<'_, ActivityHost>) -> Result<(), MountError> {
        let Some(prepared) = &self.prepared else { return Ok(()); };
        frame.present_managed_document(&self.visit, |env, _activity, slot| {
            let Some(mount) = prepared.mount(env, slot).map_err(MountError::Jni)? else { return Ok(None); };
            *self.mount.borrow_mut() = Some(mount.handle());
            Ok(Some(move |_env: &mut jni::Env<'_>| { drop(mount); Ok(()) }))
        }).map(|_| ()) // false is no installation, never editor/leave authority
    }
}
