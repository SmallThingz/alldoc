//! Tickets are supplied only by the real editor's settled Back callback.
//! This endpoint publishes results; it cannot approve leaving or dispatch Back.
use std::sync::atomic::{AtomicBool, AtomicI64, Ordering};

pub(super) struct Signals {
    thread: std::thread::ThreadId,
    live: AtomicBool,
    publishing: AtomicBool,
    last: AtomicI64,
    current: Box<dyn Fn() -> bool + Send + Sync>,
    publish: Box<dyn Fn(i64) -> bool + Send + Sync>,
}
impl Signals {
    pub(super) fn new(current: impl Fn() -> bool + Send + Sync + 'static,
        publish: impl Fn(i64) -> bool + Send + Sync + 'static) -> Self {
        Self { thread: std::thread::current().id(), live: AtomicBool::new(true),
            publishing: AtomicBool::new(false), last: AtomicI64::new(0),
            current: Box::new(current), publish: Box::new(publish) }
    }
    pub(super) fn retire(&self) { self.live.store(false, Ordering::Release); }
    fn local_live(&self) -> bool {
        self.thread == std::thread::current().id() && self.live.load(Ordering::Acquire)
    }
    pub(super) fn current(&self) -> bool {
        if !self.local_live() { return false; }
        let mut failure = Failure(self, true);
        let current = (self.current)() && self.local_live();
        failure.1 = !current;
        current
    }
    pub(super) fn publish(&self, ticket: i64) -> bool {
        if ticket <= 0 || !self.local_live() || self.publishing.swap(true, Ordering::AcqRel) { return false; }
        let _publishing = Publishing(&self.publishing);
        if ticket <= self.last.load(Ordering::Relaxed) { return false; }
        self.last.store(ticket, Ordering::Relaxed); // spent before call-out; never replay
        let mut failure = Failure(self, true);
        let sent = self.current() && (self.publish)(ticket) && self.current();
        failure.1 = !sent;
        sent
    }
}
struct Failure<'a>(&'a Signals, bool);
impl Drop for Failure<'_> { fn drop(&mut self) { if self.1 { self.0.retire(); } } }
struct Publishing<'a>(&'a AtomicBool);
impl Drop for Publishing<'_> { fn drop(&mut self) { self.0.store(false, Ordering::Release); } }

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::{Arc, Mutex, Weak};
    #[test]
    fn settled_ticket_once_newer_ticket_not_uri_or_wake_count() {
        let sent = Arc::new(Mutex::new(Vec::new())); let out = sent.clone();
        let s = Signals::new(|| true, move |t| { out.lock().unwrap().push(t); true });
        for t in [0, -1] { assert!(!s.publish(t)); }
        assert!(s.publish(1)); assert!(!s.publish(1)); assert!(s.publish(2)); assert!(!s.publish(1));
        assert_eq!(*sent.lock().unwrap(), [1, 2]);
    }
    #[test]
    fn failed_signal_and_unwind_retire_without_retry() {
        let s = Signals::new(|| true, |_| false);
        assert!(!s.publish(1)); assert!(!s.current()); assert!(!s.publish(2));
        let s = Signals::new(|| true, |_| panic!("controlled notify panic"));
        assert!(std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| s.publish(1))).is_err());
        assert!(!s.current()); assert!(!s.publish(2));
    }
    #[test]
    fn foreign_thread_does_not_spend_original_ticket() {
        let s = Arc::new(Signals::new(|| true, |_| true)); let other = s.clone();
        assert!(!std::thread::spawn(move || other.publish(1)).join().unwrap());
        assert!(s.publish(1));
    }
    #[test]
    fn reentrant_publish_refuses_without_spending_successor() {
        let owner: Arc<Mutex<Weak<Signals>>> = Default::default(); let nested = owner.clone();
        let s = Arc::new(Signals::new(|| true, move |t| {
            let s = nested.lock().unwrap().upgrade().unwrap();
            assert!(!s.publish(t+1)); true
        }));
        *owner.lock().unwrap() = Arc::downgrade(&s);
        assert!(s.publish(1)); assert!(s.publish(2));
    }
    #[test]
    fn retired_mount_a_never_publishes_into_live_b() {
        let a = Signals::new(|| true, |_| panic!("late A wake")); a.retire();
        let b = Signals::new(|| true, |_| true);
        assert!(!a.publish(1)); assert!(b.publish(1)); a.retire(); assert!(b.current());
    }
}
