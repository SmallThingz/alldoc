//! One bounded result cell per Home observation, never a source of activation.
//! A publisher keeps neither the UI owner nor its receiver alive. The original
//! registration wake is supplied by Shell; a failed publication must stop the
//! observer. The JNI Signals wrapper enforces that no-replay rule.
use super::DraftAvailability;
use std::{marker::PhantomData, rc::Rc, sync::{Arc, Mutex, Weak}};

#[derive(Clone, Copy)]
struct Sample<T> { sequence: u64, value: T }
struct Cell<T> { live: bool, next: u64, sample: Option<Sample<T>> }

pub(super) struct Inbox<T: Copy = DraftAvailability>(Arc<Mutex<Cell<T>>>, PhantomData<Rc<()>>);
#[derive(Clone)]
pub(super) struct Publisher<T: Copy = DraftAvailability>(Weak<Mutex<Cell<T>>>);

impl<T: Copy> Inbox<T> {
    pub(super) fn new() -> (Self, Publisher<T>) {
        let cell = Arc::new(Mutex::new(Cell { live: true, next: 0, sample: None }));
        let publisher = Publisher(Arc::downgrade(&cell));
        (Self(cell, PhantomData), publisher)
    }
    pub(super) fn take(&self) -> Option<T> {
        let mut cell = self.0.lock().ok()?;
        if !cell.live { return None; }
        cell.sample.take().map(|sample| sample.value)
    }
    pub(super) fn retire(&self) {
        // No user code runs under this mutex; still fail closed if it was poisoned.
        let mut cell = self.0.lock().unwrap_or_else(|e| e.into_inner());
        cell.live = false;
        cell.sample = None;
    }
}
impl<T: Copy> Drop for Inbox<T> { fn drop(&mut self) { self.retire(); } }

impl<T: Copy> Publisher<T> {
    pub(super) fn current(&self) -> bool {
        self.0.upgrade().is_some_and(|cell| cell.lock().is_ok_and(|cell| cell.live))
    }
    pub(super) fn publish(&self, value: T, notify: impl FnOnce() -> bool) -> bool {
        let Some(cell) = self.0.upgrade() else { return false; };
        let sequence = {
            let Ok(mut slot) = cell.lock() else { return false; };
            if !slot.live { return false; }
            let Some(sequence) = slot.next.checked_add(1) else {
                slot.live = false; slot.sample = None; return false;
            };
            slot.next = sequence;
            slot.sample = Some(Sample { sequence, value });
            sequence
        };
        let mut rollback = Rollback { cell: &cell, sequence, armed: true };
        // Publish before the original wake, but never keep a lock over a call-out.
        // Wake success is NOT delivery or permission to open a draft.
        let ok = notify() && self.current();
        rollback.armed = !ok;
        ok
    }
}
struct Rollback<'a, T> { cell: &'a Mutex<Cell<T>>, sequence: u64, armed: bool }
impl<T> Drop for Rollback<'_, T> {
    fn drop(&mut self) {
        if !self.armed { return; }
        let mut slot = self.cell.lock().unwrap_or_else(|e| e.into_inner());
        if slot.sample.as_ref().is_some_and(|sample| sample.sequence == self.sequence) {
            slot.sample = None; // never erase a later coalesced result
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use DraftAvailability::{Absent, Present, Unavailable};
    use std::cell::Cell as Counter;

    #[test]
    fn original_wake_sees_published_result_without_a_locked_mailbox() {
        let (inbox, publisher) = Inbox::new();
        assert!(publisher.publish(Present, || { assert_eq!(inbox.take(), Some(Present)); true }));
        assert_eq!(inbox.take(), None); // another wake is not another result
    }
    #[test]
    fn coalesced_samples_keep_only_the_latest_current_value() {
        let (inbox, publisher) = Inbox::new();
        for value in [Present, Absent, Present] { assert!(publisher.publish(value, || true)); }
        assert_eq!(inbox.take(), Some(Present));
        assert_eq!(inbox.take(), None);
    }
    #[test]
    fn failed_or_panicking_signal_removes_only_its_own_entry() {
        let (inbox, publisher) = Inbox::new();
        assert!(!publisher.publish(Present, || false));
        assert_eq!(inbox.take(), None);
        let failed = std::panic::catch_unwind(|| publisher.publish(Unavailable, || panic!("controlled wake failure")));
        assert!(failed.is_err()); assert_eq!(inbox.take(), None);
        // This also exercises reentrancy: an older failed wake cannot remove a
        // later publication. Production Signals separately refuses recursion.
        assert!(!publisher.publish(Unavailable, || { assert!(publisher.publish(Absent, || true)); false }));
        assert_eq!(inbox.take(), Some(Absent));
    }
    #[test]
    fn canceled_home_a_late_success_and_error_cannot_wake_or_change_home_b() {
        let (a, old) = Inbox::new();
        assert!(old.publish(Present, || true));
        a.retire();
        let (b, current) = Inbox::new();
        assert!(current.publish(Absent, || true));
        let calls = Counter::new(0);
        for value in [Present, Unavailable] {
            assert!(!old.publish(value, || { calls.set(calls.get()+1); true }));
        }
        drop(a);
        assert_eq!(calls.get(), 0); assert!(!old.current());
        assert_eq!(b.take(), Some(Absent)); assert!(current.current());
    }
    #[test]
    fn retirement_during_notify_discards_that_result_without_retaining_owner() {
        let (inbox, publisher) = Inbox::new();
        assert!(!publisher.publish(Present, || { inbox.retire(); true }));
        assert_eq!(inbox.take(), None);
        drop(inbox);
        assert!(publisher.0.upgrade().is_none());
    }
    #[test]
    fn sequence_exhaustion_refuses_without_calling_the_wake() {
        let (inbox, publisher) = Inbox::<DraftAvailability>::new();
        inbox.0.lock().unwrap().next = u64::MAX;
        assert!(!publisher.publish(Present, || panic!("overflow wake")));
        assert!(!publisher.current()); assert_eq!(inbox.take(), None);
    }

}
