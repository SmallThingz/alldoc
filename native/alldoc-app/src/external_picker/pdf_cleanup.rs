//! Bounded explicit retirement; a failed close remains a close-only worker owner.
pub(super) fn retire<D, E>(active: &mut Option<D>, debt: &mut Option<D>, mut close: impl FnMut(&mut D) -> Result<(), E>) -> Result<(), E> {
    let Some(mut doc) = active.take() else { return Ok(()) };
    let first = close(&mut doc);
    if first.is_err() && close(&mut doc).is_err() {
        // This owner cannot be rendered again, or replaced by a retry request.
        *debt = Some(doc);
    }
    first // A successful cleanup retry never turns the original failure into success.
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{cell::Cell, rc::Rc};
    struct Owner(Rc<Cell<u32>>);
    impl Drop for Owner { fn drop(&mut self) { self.0.set(self.0.get() + 1); } }
    #[test]
    fn two_failed_closes_keep_the_exact_owner_out_of_the_renderable_slot() {
        let drops = Rc::new(Cell::new(0));
        let mut active = Some(Owner(drops.clone()));
        let mut debt = None;
        let mut attempts = 0;
        assert_eq!(retire(&mut active, &mut debt, |_| { attempts += 1; Err("close failed") }), Err("close failed"));
        assert!(active.is_none());
        assert!(debt.is_some());
        assert_eq!(attempts, 2);
        assert_eq!(drops.get(), 0);
        assert_eq!(retire::<_, &str>(&mut active, &mut debt, |_| panic!("automatic retry")), Ok(()));
        assert_eq!(drops.get(), 0);
        drop(debt); // Only the original worker's exit releases the retained close-only slot.
        assert_eq!(drops.get(), 1);
    }
    #[test]
    fn successful_retry_keeps_the_failure_verdict_without_a_cleanup_debt() {
        let mut active = Some(()); let mut debt = None; let mut n = 0;
        assert_eq!(retire(&mut active, &mut debt, |_| { n += 1; if n == 1 { Err("first") } else { Ok(()) } }), Err("first"));
        assert!(active.is_none() && debt.is_none()); assert_eq!(n, 2);
    }
    #[test]
    fn successful_first_close_has_no_second_attempt() {
        let mut active = Some(()); let mut debt = None; let mut n = 0;
        assert_eq!(retire::<_, ()>(&mut active, &mut debt, |_| { n += 1; Ok(()) }), Ok(()));
        assert_eq!(n, 1); assert!(debt.is_none());
    }
}
