//! One main-thread reply. The original editor supplies the decision, never this gate.
use std::sync::atomic::{AtomicBool, Ordering};

pub(super) struct Signal {
    thread: std::thread::ThreadId,
    live: AtomicBool,
    answered: AtomicBool,
    current: Box<dyn Fn() -> bool + Send + Sync>,
}
impl Signal {
    pub(super) fn new(current: impl Fn() -> bool + Send + Sync + 'static) -> Self {
        Self { thread: std::thread::current().id(), live: AtomicBool::new(true),
            answered: AtomicBool::new(false), current: Box::new(current) }
    }
    pub(super) fn retire(&self) { self.live.store(false, Ordering::Release); }
    fn local_live(&self) -> bool {
        self.thread == std::thread::current().id() && self.live.load(Ordering::Acquire)
    }
    pub(super) fn current(&self) -> bool {
        if !self.local_live() { return false; }
        let mut guard = Failure(self, true);
        let ok = (self.current)() && self.local_live();
        guard.1 = !ok;
        ok
    }
    pub(super) fn answer<E>(&self, accepted: bool, deliver: impl FnOnce(bool) -> Result<(), E>) -> Result<bool, E> {
        if !self.local_live() || self.answered.swap(true, Ordering::AcqRel) { return Ok(false); }
        let mut guard = Failure(self, true);
        let decision = accepted && self.current();
        if !self.local_live() { return Ok(false); }
        // Negative decisions are not approvals and do not need to call a failed
        // predicate again. DecisionReply still authenticates this exact attempt.
        deliver(decision)?;
        guard.1 = false;
        Ok(true)
    }
}
struct Failure<'a>(&'a Signal, bool);
impl Drop for Failure<'_> { fn drop(&mut self) { if self.1 { self.0.retire(); } } }

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::{Arc, Mutex, Weak, atomic::AtomicUsize};
    #[test]
    fn actual_answer_is_once_and_does_not_invent_approval() {
        for accepted in [false, true] {
            let calls = AtomicUsize::new(0);
            let s = Signal::new(|| true);
            assert_eq!(s.answer(accepted, |v| { assert_eq!(v, accepted); calls.fetch_add(1, Ordering::Relaxed); Ok::<_, ()>(()) }), Ok(true));
            assert!(s.current()); // checkpoint/publication checks may still use the original proof
            assert_eq!(s.answer(!accepted, |_| panic!("duplicate answer")), Ok::<_, ()>(false));
            assert_eq!(calls.load(Ordering::Relaxed), 1);
        }
    }
    #[test]
    fn retired_a_cannot_answer_or_withdraw_live_b() {
        let a = Signal::new(|| true); let b = Signal::new(|| true);
        a.retire();
        for value in [true, false] {
            assert_eq!(a.answer(value, |_| panic!("late A delivery")), Ok::<_, ()>(false));
        }
        assert_eq!(b.answer(true, |value| { assert!(value); Ok::<_, ()>(()) }), Ok(true));
        a.retire(); assert!(b.current());
    }
    #[test]
    fn failed_proof_and_reentrant_retirement_refuse_positive_reply() {
        let invalid = Signal::new(|| false);
        assert_eq!(invalid.answer(true, |_| panic!("invalid proof")), Ok::<_, ()>(false));
        let holder: Arc<Mutex<Weak<Signal>>> = Default::default(); let h = holder.clone();
        let s = Arc::new(Signal::new(move || { h.lock().unwrap().upgrade().unwrap().retire(); true }));
        *holder.lock().unwrap() = Arc::downgrade(&s);
        assert_eq!(s.answer(true, |_| panic!("withdrawn inside predicate")), Ok::<_, ()>(false));
    }
    #[test]
    fn nested_delivery_and_failed_delivery_are_never_replayed() {
        let s = Signal::new(|| true);
        assert_eq!(s.answer(true, |_| { assert_eq!(s.answer(false, |_| panic!("reentry")), Ok::<_, ()>(false)); Err("delivery failed") }), Err("delivery failed"));
        assert!(!s.current());
        assert_eq!(s.answer(true, |_| panic!("failed reply retried")), Ok::<_, ()>(false));
    }
    #[test]
    fn panic_retires_before_native_boundary_and_denial_does_not_call_predicate() {
        let s = Signal::new(|| panic!("controlled predicate failure"));
        assert!(std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| s.current())).is_err());
        assert!(!s.current());
        let denial = Signal::new(|| panic!("denial must not ask for approval"));
        assert_eq!(denial.answer(false, |v| { assert!(!v); Ok::<_, ()>(()) }), Ok(true));
        let panicking = Signal::new(|| true);
        assert!(std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| panicking.answer(true, |_| -> Result<(), ()> { panic!("controlled delivery failure") }))).is_err());
        assert!(!panicking.current());
    }
    #[test]
    fn foreign_thread_does_not_spend_the_owner_reply() {
        let s = Arc::new(Signal::new(|| true)); let foreign = s.clone();
        std::thread::spawn(move || {
            assert!(!foreign.current());
            assert_eq!(foreign.answer(true, |_| panic!("foreign delivery")), Ok::<_, ()>(false));
        }).join().unwrap();
        assert_eq!(s.answer(true, |_| Ok::<_, ()>(())), Ok(true));
    }
}
