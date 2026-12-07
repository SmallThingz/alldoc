//! One synchronous JNI call on the original document worker, never a service activation.
use std::{cell::RefCell, marker::PhantomData, rc::Rc, sync::atomic::{AtomicU64, Ordering}};

static NEXT: AtomicU64 = AtomicU64::new(1);
struct Active { nonce: u64, current: Box<dyn Fn() -> bool> }
thread_local! { static ACTIVE: RefCell<Option<Active>> = const { RefCell::new(None) }; }

pub(super) struct CallScope { nonce: u64, _worker: PhantomData<Rc<()>> }
impl CallScope {
    pub(super) fn enter(current: impl Fn() -> bool + 'static) -> Option<Self> {
        ACTIVE.with(|slot| {
            let mut slot = slot.try_borrow_mut().ok()?;
            if slot.is_some() || !current() { return None; }
            let nonce = NEXT.fetch_update(Ordering::Relaxed, Ordering::Relaxed,
                |n| (n < i64::MAX as u64).then_some(n + 1)).ok()?;
            *slot = Some(Active { nonce, current: Box::new(current) });
            Some(Self { nonce, _worker: PhantomData })
        })
    }
    pub(super) fn nonce(&self) -> i64 { self.nonce as i64 }
}
impl Drop for CallScope {
    fn drop(&mut self) {
        let _ = ACTIVE.try_with(|slot| {
            if let Ok(mut slot) = slot.try_borrow_mut()
                && slot.as_ref().is_some_and(|a| a.nonce == self.nonce) { *slot = None; }
        });
    }
}

pub(super) fn current(nonce: i64) -> bool {
    nonce > 0 && ACTIVE.try_with(|slot| slot.try_borrow().ok().is_some_and(|slot|
        slot.as_ref().is_some_and(|a| a.nonce == nonce as u64 && (a.current)())
    )).unwrap_or(false)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::{Arc, atomic::AtomicBool};
    #[test]
    fn cancelled_a_cannot_borrow_b_or_revive_after_the_call() {
        let cancelled = Arc::new(AtomicBool::new(false));
        let flag = cancelled.clone();
        let a = CallScope::enter(move || !flag.load(Ordering::Acquire)).unwrap();
        let old = a.nonce();
        assert!(current(old));
        cancelled.store(true, Ordering::Release);
        assert!(!current(old));
        drop(a);
        let b = CallScope::enter(|| true).unwrap();
        assert_ne!(old, b.nonce());
        assert!(!current(old));
        assert!(current(b.nonce()));
        let fresh = b.nonce();
        drop(b);
        assert!(!current(fresh));
    }
    #[test]
    fn a_foreign_worker_with_its_own_call_cannot_use_the_original_nonce() {
        let a = CallScope::enter(|| true).unwrap();
        let old = a.nonce();
        std::thread::spawn(move || {
            let b = CallScope::enter(|| true).unwrap();
            assert_ne!(old, b.nonce());
            assert!(!current(old));
            assert!(current(b.nonce()));
        }).join().unwrap();
        assert!(current(old));
    }
    #[test]
    fn rejected_nested_or_precancelled_calls_do_not_replace_the_owner() {
        assert!(CallScope::enter(|| false).is_none());
        let a = CallScope::enter(|| true).unwrap();
        assert!(CallScope::enter(|| true).is_none());
        assert!(current(a.nonce()));
        assert!(!current(0));
        assert!(!current(-1));
    }
    #[test]
    fn unwinding_retires_only_the_scoped_call() {
        let mut nonce = 0;
        let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            let call = CallScope::enter(|| true).unwrap();
            nonce = call.nonce();
            panic!("test call failure");
        }));
        assert!(!current(nonce));
        let b = CallScope::enter(|| true).unwrap();
        assert!(current(b.nonce()));
    }
}
