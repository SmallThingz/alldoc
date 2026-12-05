//! Feature-on provider capacity. A worker owns its place until it actually exits;
//! the UI can stop listening sooner. A wake is only a request to reconsider Fit.
use native_ui::android::ServiceWake;
use std::sync::{Arc, Mutex, MutexGuard};

#[derive(Clone, Copy, PartialEq, Eq)]
enum Watch { Idle, Armed, Dirty, Retired }

struct Member<W> {
    // Fresh allocation per claim, even for two claims using the same ServiceWake.
    owner: Arc<W>,
    watch: Watch,
}

struct Roster<W>([Option<Member<W>>; 2]);

impl<W> Roster<W> {
    const fn new() -> Self { Self([None, None]) }

    fn claim(&mut self, owner: &Arc<W>) -> bool {
        let Some(slot) = self.0.iter_mut().find(|s| s.is_none()) else { return false };
        *slot = Some(Member { owner: Arc::clone(owner), watch: Watch::Idle });
        true
    }

    fn index(&self, owner: &Arc<W>) -> Option<usize> {
        self.0.iter().position(|s| s.as_ref().is_some_and(|m| Arc::ptr_eq(&m.owner, owner)))
    }

    fn solo(&self, owner: &Arc<W>) -> bool {
        self.index(owner).is_some_and(|i| self.0[1-i].is_none()
            && self.0[i].as_ref().unwrap().watch != Watch::Retired)
    }

    fn solo_or_arm(&mut self, owner: &Arc<W>) -> bool {
        let Some(i) = self.index(owner) else { return false };
        let solo = self.0[1-i].is_none();
        let watch = &mut self.0[i].as_mut().unwrap().watch;
        if *watch == Watch::Retired { return false; }
        if !solo && *watch == Watch::Idle { *watch = Watch::Armed; }
        solo
    }

    fn cancel(&mut self, owner: &Arc<W>, retire: bool) {
        if let Some(i) = self.index(owner) {
            let watch = &mut self.0[i].as_mut().unwrap().watch;
            if *watch != Watch::Retired { *watch = if retire { Watch::Retired } else { Watch::Idle }; }
        }
    }

    fn take_redraw(&mut self, owner: &Arc<W>) -> bool {
        let Some(i) = self.index(owner) else { return false };
        let solo = self.0[1-i].is_none();
        let watch = &mut self.0[i].as_mut().unwrap().watch;
        if *watch != Watch::Dirty { return false; }
        // Another claim may have won the race with delivery. Don't redraw for
        // it, but keep the still-interested route waiting for the next release.
        *watch = if solo { Watch::Idle } else { Watch::Armed };
        solo
    }

    fn release(&mut self, owner: &Arc<W>) -> Option<Arc<W>> {
        let i = self.index(owner)?;
        self.0[i] = None; // caller still owns this Arc until after unlocking
        let survivor = self.0[1-i].as_mut()?;
        if survivor.watch != Watch::Armed { return None; }
        survivor.watch = Watch::Dirty;
        Some(Arc::clone(&survivor.owner))
    }
}

static ROSTER: Mutex<Roster<ServiceWake>> = Mutex::new(Roster::new());
fn roster() -> MutexGuard<'static, Roster<ServiceWake>> {
    ROSTER.lock().unwrap_or_else(|e| e.into_inner())
}

pub(super) struct CapacitySlot(Arc<ServiceWake>);
pub(super) struct Interest(Arc<ServiceWake>);

impl CapacitySlot {
    pub(super) fn claim(wake: &ServiceWake) -> Option<(Self, Interest)> {
        let owner = Arc::new(wake.clone());
        if !roster().claim(&owner) { return None; }
        Some((Self(Arc::clone(&owner)), Interest(owner)))
    }
}

impl Drop for CapacitySlot {
    fn drop(&mut self) {
        let notify = { let mut r = roster(); r.release(&self.0) };
        if let Some(wake) = notify { let _ = wake.wake(); }
    }
}

impl Interest {
    pub(super) fn solo_or_arm(&self) -> bool { roster().solo_or_arm(&self.0) }
    pub(super) fn solo(&self) -> bool { roster().solo(&self.0) }
    pub(super) fn disarm(&self) { roster().cancel(&self.0, false); }
    pub(super) fn take_redraw(&self) -> bool { roster().take_redraw(&self.0) }
}
impl Drop for Interest {
    fn drop(&mut self) { roster().cancel(&self.0, true); }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn arm_and_release_linearize_in_either_order() {
        for arm_first in [true, false] {
            let mut r = Roster::new();
            let (a, b, foreign) = (Arc::new(1), Arc::new(2), Arc::new(1));
            assert!(r.claim(&a) && r.claim(&b) && !r.claim(&foreign));
            assert!(!r.solo_or_arm(&foreign) && !r.solo(&a));
            if arm_first {
                assert!(!r.solo_or_arm(&a) && !r.solo_or_arm(&a));
            }
            assert!(!r.solo_or_arm(&b)); // outgoing holder's own arm never gets notified
            let notify = r.release(&b);
            if arm_first {
                assert!(Arc::ptr_eq(&notify.unwrap(), &a));
                assert!(r.take_redraw(&a) && !r.take_redraw(&a));
            } else {
                assert!(notify.is_none() && !r.take_redraw(&a));
            }
            assert!(r.solo_or_arm(&a) && r.solo(&a));
            assert!(!r.solo(&b) && !r.take_redraw(&b) && r.release(&b).is_none());
        }
    }

    #[test]
    fn dirty_edges_coalesce_and_refill_before_delivery_rearms() {
        let mut r = Roster::new();
        let (a, b, c, d) = (Arc::new(1), Arc::new(2), Arc::new(3), Arc::new(4));
        assert!(r.claim(&a) && r.claim(&b) && !r.solo_or_arm(&a));
        assert!(Arc::ptr_eq(&r.release(&b).unwrap(), &a));
        assert!(r.claim(&c) && !r.solo_or_arm(&a));
        assert!(r.release(&c).is_none()); // dirty still has a wake outstanding
        assert!(r.claim(&d) && !r.take_redraw(&a) && !r.take_redraw(&a));
        assert!(Arc::ptr_eq(&r.release(&d).unwrap(), &a));
        assert!(r.take_redraw(&a) && !r.take_redraw(&a));
    }

    #[test]
    fn wake_captured_before_exit_cannot_target_a_reused_slot() {
        let mut r = Roster::new();
        let (a, b, next) = (Arc::new(1), Arc::new(2), Arc::new(1));
        assert!(r.claim(&a) && r.claim(&b) && !r.solo_or_arm(&a));
        let queued = r.release(&b).unwrap();
        r.cancel(&a, true);
        assert!(!r.take_redraw(&a) && !r.solo_or_arm(&a));
        assert!(r.claim(&next) && !r.solo_or_arm(&next));
        assert!(Arc::ptr_eq(&r.release(&a).unwrap(), &next));
        assert!(Arc::ptr_eq(&queued, &a) && !Arc::ptr_eq(&queued, &next));
        assert!(!r.take_redraw(&queued) && r.take_redraw(&next) && !r.take_redraw(&next));
    }

    #[test]
    fn disarm_and_retirement_cancel_even_an_in_transit_notification() {
        let mut r = Roster::new();
        let (old, blocker, next) = (Arc::new(7), Arc::new(8), Arc::new(7));
        assert!(r.claim(&old) && r.claim(&blocker) && !r.solo_or_arm(&old));
        r.cancel(&old, false);
        assert!(r.release(&blocker).is_none()); // disarmed before release
        assert!(r.claim(&blocker) && !r.solo_or_arm(&old));
        let queued = r.release(&blocker).unwrap();
        r.cancel(&old, false);
        assert!(!r.take_redraw(&queued)); // disarmed after release
        assert!(r.claim(&blocker) && !r.solo_or_arm(&old));
        r.cancel(&old, true); // UI exits; blocked worker still costs a slot
        r.cancel(&old, false); // cannot undo retirement
        assert!(!r.solo_or_arm(&old) && !r.claim(&next));
        assert!(r.release(&blocker).is_none() && !r.solo(&old));
        assert!(r.release(&old).is_none() && r.claim(&next));
        r.cancel(&old, true); // worker-first rollback / stale interest drop
        assert!(r.solo(&next) && !r.solo_or_arm(&queued) && !r.take_redraw(&queued));
        assert!(r.release(&old).is_none() && r.solo(&next));
    }
}
