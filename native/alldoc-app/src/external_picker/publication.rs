//! The original worker's one-reply mailbox. There is exactly one producer;
//! the UI only takes entries and never writes them. No lock crosses a wake.
use std::sync::Mutex;
#[cfg(any(feature = "managed-document-editor", test))]
use std::sync::atomic::{AtomicU8, Ordering};

pub(super) fn publish<R>(out: &Mutex<Option<R>>, reply: R,
    current: impl Fn() -> bool, notify: impl FnOnce() -> bool) -> bool {
    if !current() { return false; }
    {
        let mut slot = out.lock().unwrap_or_else(|e| e.into_inner());
        // current is the worker's atomic stop/proof check, not a UI callback.
        if !current() || slot.is_some() { return false; }
        *slot = Some(reply);
    }
    if current() && notify() { return true; }
    // Still this sole producer's publication, or already consumed by the UI.
    // Drop file/error before worker exit; do not signal again or touch another flow.
    let rejected = { out.lock().unwrap_or_else(|e| e.into_inner()).take() };
    drop(rejected);
    false
}

/// One-way UI installation boundary. Pending proof revocation stops an opener;
/// after the matching result is installed, ordinary Live cancellation owns it.
#[cfg(any(feature = "managed-document-editor", test))]
#[derive(Default)]
pub(super) struct ResumeState(AtomicU8);
#[cfg(any(feature = "managed-document-editor", test))]
impl ResumeState {
    const PENDING: u8 = 0;
    const INSTALLED: u8 = 1;
    const RETIRED: u8 = 2;
    pub(super) fn pending(&self) -> bool { self.0.load(Ordering::Acquire) == Self::PENDING }
    pub(super) fn current(&self, proof: impl FnOnce() -> bool) -> bool {
        match self.0.load(Ordering::Acquire) {
            Self::INSTALLED => return true,
            Self::PENDING => (),
            _ => return false,
        }
        let live = proof();
        // UI install/retirement can race the proof query. In particular, a
        // subsequent pause cannot retire a Reader whose result was installed.
        match self.0.load(Ordering::Acquire) {
            Self::PENDING => live,
            Self::INSTALLED => true,
            _ => false,
        }
    }
    pub(super) fn install(&self) -> bool {
        self.0.compare_exchange(Self::PENDING, Self::INSTALLED, Ordering::AcqRel, Ordering::Acquire).is_ok()
    }
    pub(super) fn retire(&self) { self.0.store(Self::RETIRED, Ordering::Release); }
}

#[cfg(test)]
mod tests;
