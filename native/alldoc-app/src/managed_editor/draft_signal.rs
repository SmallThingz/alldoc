//! Per-observation callbacks only. The caller supplies the original ticket/mailbox/wake.
use std::sync::atomic::{AtomicBool, Ordering};

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(crate) enum DraftAvailability { Absent, Present, Unavailable }
impl TryFrom<i32> for DraftAvailability {
    type Error = ();
    fn try_from(value: i32) -> Result<Self, ()> {
        match value { 0 => Ok(Self::Absent), 1 => Ok(Self::Present), 2 => Ok(Self::Unavailable), _ => Err(()) }
    }
}

pub(super) struct Signals {
    thread: std::thread::ThreadId,
    live: AtomicBool,
    publishing: AtomicBool,
    current: Box<dyn Fn() -> bool + Send + Sync>,
    values: std::ops::RangeInclusive<i32>,
    publish: Box<dyn Fn(i32) -> bool + Send + Sync>,
}
impl Signals {
    pub(super) fn new(current: impl Fn() -> bool + Send + Sync + 'static,
        publish: impl Fn(DraftAvailability) -> bool + Send + Sync + 'static) -> Self {
        Self::for_values(0..=2, current, move |raw| DraftAvailability::try_from(raw).is_ok_and(&publish))
    }
    pub(super) fn for_values(values: std::ops::RangeInclusive<i32>,
        current: impl Fn() -> bool + Send + Sync + 'static, publish: impl Fn(i32) -> bool + Send + Sync + 'static) -> Self {
        Self { values, thread: std::thread::current().id(), live: AtomicBool::new(true),
            publishing: AtomicBool::new(false), current: Box::new(current), publish: Box::new(publish) }
    }
    pub(super) fn retire(&self) { self.live.store(false, Ordering::Release); }
    pub(super) fn current(&self) -> bool {
        // A foreign call refuses without retiring the real main-thread observation.
        if self.thread != std::thread::current().id() { return false; }
        let mut failed = Failed(self, true);
        let ok = self.live.load(Ordering::Acquire) && (self.current)() && self.live.load(Ordering::Acquire);
        failed.1 = !ok;
        ok
    }
    pub(super) fn publish(&self, value: i32) -> bool {
        if self.thread != std::thread::current().id() { return false; }
        let mut failed = Failed(self, true);
        if !self.values.contains(&value) { return false; }
        if self.publishing.swap(true, Ordering::AcqRel) { return false; }
        let _publishing = Publishing(&self.publishing);
        // Publication owns rollback of its exact mailbox entry if signaling fails.
        // No lock is held over that callback. A wake is not an acknowledgment.
        let ok = self.current() && (self.publish)(value) && self.current();
        failed.1 = !ok;
        ok
    }
}
// On unwind, retire the observation before the JNI boundary converts the panic.
struct Failed<'a>(&'a Signals, bool);
impl Drop for Failed<'_> { fn drop(&mut self) { if self.1 { self.0.retire(); } } }
struct Publishing<'a>(&'a AtomicBool);
impl Drop for Publishing<'_> { fn drop(&mut self) { self.0.store(false, Ordering::Release); } }

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::{Arc, Mutex, Weak, atomic::{AtomicUsize, AtomicU64}};
    #[test]
    fn typed_samples_and_invalid_metadata_fail_closed() {
        let samples = Arc::new(Mutex::new(Vec::new())); let values = samples.clone();
        let signal = Signals::new(|| true, move |v| { values.lock().unwrap().push(v); true });
        for v in 0..=2 { assert!(signal.publish(v)); }
        assert_eq!(*samples.lock().unwrap(), [DraftAvailability::Absent, DraftAvailability::Present, DraftAvailability::Unavailable]);
        assert!(!signal.publish(-1)); assert!(!signal.current()); assert!(!signal.publish(1));
        assert_eq!(samples.lock().unwrap().len(), 3);
    }
    #[test]
    fn failed_or_panicking_publication_is_not_retried() {
        for panic in [false, true] {
            let calls = Arc::new(AtomicUsize::new(0)); let c = calls.clone();
            let signal = Signals::new(|| true, move |_| { c.fetch_add(1, Ordering::Relaxed); assert!(!panic, "controlled publication panic"); false });
            let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| signal.publish(1)));
            assert!(!signal.current()); assert!(!signal.publish(0)); assert_eq!(calls.load(Ordering::Relaxed), 1);
        }
    }
    #[test]
    fn canceled_a_and_its_late_error_cannot_publish_into_current_b() {
        let ticket = Arc::new(AtomicU64::new(1)); let published = Arc::new(Mutex::new(Vec::new()));
        let make = |id| { let t=ticket.clone(); let p=published.clone();
            Signals::new(move || t.load(Ordering::Acquire)==id,
                move |v| { p.lock().unwrap().push((id,v)); true }) };
        let a=make(1); assert!(a.publish(0)); ticket.store(2,Ordering::Release);
        let b=make(2); assert!(b.publish(1)); assert!(!a.publish(2)); a.retire();
        assert!(b.current()); assert_eq!(*published.lock().unwrap(), [(1,DraftAvailability::Absent),(2,DraftAvailability::Present)]);
    }
    #[test]
    fn reentrant_retirement_revokes_only_that_callback() {
        let holder: Arc<Mutex<Weak<Signals>>> = Default::default(); let h=holder.clone();
        let a=Arc::new(Signals::new(|| true, move |_| { h.lock().unwrap().upgrade().unwrap().retire(); true }));
        *holder.lock().unwrap()=Arc::downgrade(&a);
        let b=Signals::new(|| true, |_| true);
        assert!(!a.publish(1)); assert!(!a.current()); assert!(b.publish(1));
    }
    #[test]
    fn nested_publication_is_not_a_second_result() {
        let holder: Arc<Mutex<Weak<Signals>>> = Default::default(); let h=holder.clone();
        let calls=Arc::new(AtomicUsize::new(0)); let c=calls.clone();
        let a=Arc::new(Signals::new(|| true, move |_| { c.fetch_add(1,Ordering::Relaxed);
            let same=h.lock().unwrap().upgrade().unwrap(); assert!(!same.publish(2)); true }));
        *holder.lock().unwrap()=Arc::downgrade(&a);
        assert!(!a.publish(1)); assert!(!a.current()); assert_eq!(calls.load(Ordering::Relaxed),1);
    }
    #[test]
    fn foreign_thread_refuses_without_withdrawing_the_original() {
        let signal=Arc::new(Signals::new(|| true, |_| true)); let other=signal.clone();
        std::thread::spawn(move || { assert!(!other.current()); assert!(!other.publish(1)); }).join().unwrap();
        assert!(signal.current()); assert!(signal.publish(1));
    }
}

#[cfg(test)]
#[path = "draft_mailbox_callbacks_tests.rs"]
mod mailbox_integration;
