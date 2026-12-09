//! One gate per host, shared by its routes. Only the reservation crosses threads.
//! A wait id names a fresh, monotonically increasing request for this host.
use super::zoom_worker::ZoomImage;
use native_ui::{android::{AndroidBitmap, ServiceWake}, dsl::{Content, Node}};
use std::{
    cell::{Cell, RefCell},
    ptr,
    sync::{Arc, atomic::{AtomicBool, Ordering}},
};

#[derive(Default)]
struct Pool {
    occupied: AtomicBool,
    redraw: AtomicBool,
}

impl Pool {
    fn notify(&self, wake: &ServiceWake) {
        self.redraw.store(true, Ordering::Release);
        let _ = wake.wake();
    }
}

/// Move this claim with the worker job, result and mounted image, never the route.
pub(crate) struct Credit {
    pool: Arc<Pool>,
    wake: ServiceWake,
    id: u64,
}

impl Credit {
    pub(super) fn covers(&self, id: u64) -> bool { self.id == id }
}

impl Drop for Credit {
    fn drop(&mut self) {
        self.pool.occupied.store(false, Ordering::Release);
        self.pool.notify(&self.wake);
    }
}

#[derive(Default, Clone, Copy, PartialEq, Eq)]
enum Phase { #[default] Known, Submitting, Uncertain }

struct Ledger<T> {
    phase: Cell<Phase>,
    // Pin *before* entering the host. A distinct crop can never replace this
    // directly, so even an ambiguous attempt needs only one strong reference.
    pin: RefCell<Option<Arc<T>>>,
    proof: Cell<Option<u64>>,
    spent: Cell<Option<u64>>,
}

impl<T> Default for Ledger<T> {
    fn default() -> Self {
        Self { phase: Cell::default(), pin: RefCell::default(), proof: Cell::default(), spent: Cell::default() }
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Leaves { Empty, Exact, Other, Rejected }

fn leaves(root: &Node<'_>, target: Option<&AndroidBitmap>) -> Leaves {
    // Core 54ec6a66: RadioGroup also borrows arbitrary Nodes, not just labels.
    #[allow(unreachable_patterns)] // Additional unified Core features must fail closed.
    let children = match &root.content {
        Content::Frame { children } | Content::PassThroughFrame { children } => *children,
        Content::RadioGroup { group } => group.children,
        Content::Text { .. } | Content::Button { .. } | Content::TextField { .. }
        | Content::SelectableText { .. } | Content::CheckboxChip { .. }
        | Content::Radio { .. } => return Leaves::Empty,
        // Managed Library rows and Retry are text buttons; the failure message is a
        // live-region TextView. Neither can reference the crop. Do not generalize
        // this to all Presented controls (or to unknown future variants).
        #[cfg(feature = "managed-document-editor")]
        Content::Presented(native_ui::dsl::ControlPresentation::NamedButton(_))
        | Content::AndroidPoliteStatus { .. } => return Leaves::Empty,
        Content::AndroidBitmap { image } => return if target.is_some_and(|t| ptr::eq(t, *image)) {
            Leaves::Exact
        } else {
            Leaves::Other
        },
        _ => return Leaves::Rejected,
    };
    let mut seen = Leaves::Empty;
    for child in children {
        match leaves(child, target) {
            Leaves::Empty => {}
            one @ (Leaves::Exact | Leaves::Other) if seen == Leaves::Empty => seen = one,
            _ => return Leaves::Rejected,
        }
    }
    seen
}

struct InSubmit<'a>(&'a Cell<Phase>);
impl Drop for InSubmit<'_> {
    fn drop(&mut self) { self.0.set(Phase::Uncertain); }
}

impl<T> Ledger<T> {
    fn needs_empty(&self) -> bool {
        self.phase.get() != Phase::Known || self.pin.borrow().is_some()
    }

    /// Notify on edges only. In particular repeated blank frames for the same
    /// wait and repeated failed recovery frames cannot drive a redraw loop.
    fn present<E>(&self, actual: Leaves, crop: Option<&Arc<T>>, wait: Option<u64>,
        occupied: bool, submit: impl FnOnce() -> Result<(), E>, notify: impl FnOnce(),
    ) -> Option<Result<(), E>> {
        let prior = self.phase.get();
        if prior == Phase::Submitting { return None; }
        let old_proof = self.proof.take();
        let had_pin = self.pin.borrow().is_some();
        match (actual, crop) {
            (Leaves::Empty, None) => {}
            (Leaves::Other, None) if prior == Phase::Known && !had_pin && !occupied => {}
            // Unclassified stock can be submitted, but can never certify detach.
            (Leaves::Rejected, None) if prior == Phase::Known && !had_pin && !occupied && wait.is_none() => {}
            (Leaves::Exact, Some(image)) if prior == Phase::Known => {
                let mut pin = self.pin.borrow_mut();
                if let Some(old) = pin.as_ref() {
                    if !Arc::ptr_eq(old, image) { return None; }
                } else {
                    *pin = Some(Arc::clone(image));
                }
            }
            _ => return None,
        }
        self.phase.set(Phase::Submitting);
        let result = {
            let _guard = InSubmit(&self.phase);
            submit()
        };
        if result.is_err() {
            if prior != Phase::Uncertain { notify(); }
            return Some(result);
        }
        let retired = if actual == Leaves::Empty { self.pin.take() } else { None };
        let proof = wait.filter(|id| actual == Leaves::Empty && !occupied && !had_pin
            && self.spent.get().is_none_or(|spent| *id > spent));
        self.proof.set(proof);
        self.phase.set(Phase::Known);
        // State is published before any destructor (Credit::drop can wake).
        drop(retired);
        if prior == Phase::Uncertain || had_pin && actual == Leaves::Empty
            || proof.is_some() && old_proof != proof { notify(); }
        Some(result)
    }
}

#[derive(Default)]
pub(crate) struct Gate { mount: Ledger<ZoomImage>, pool: Arc<Pool> }

impl Gate {
    pub(super) fn showing(&self, image: &Arc<ZoomImage>) -> bool {
        self.mount.phase.get() == Phase::Known
            && self.mount.pin.borrow().as_ref().is_some_and(|pin| Arc::ptr_eq(pin, image))
    }

    pub(crate) fn blocked(&self) -> bool {
        self.needs_empty() || self.pool.occupied.load(Ordering::Acquire)
    }
    pub(crate) fn uncertain(&self) -> bool { self.mount.phase.get() == Phase::Uncertain }
    pub(crate) fn needs_empty(&self) -> bool { self.mount.needs_empty() }
    pub(crate) fn take_redraw(&self) -> bool {
        self.pool.redraw.swap(false, Ordering::AcqRel)
    }

    pub(crate) fn credit(&self, id: u64, wake: &ServiceWake) -> Option<Arc<Credit>> {
        let m = &self.mount;
        if m.needs_empty() || m.proof.get() != Some(id) { return None; }
        self.pool.occupied.compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire).ok()?;
        m.proof.set(None);
        m.spent.set(Some(id));
        Some(Arc::new(Credit { pool: self.pool.clone(), wake: wake.clone(), id }))
    }

    // Shell is outside external_picker: keep crop tokens private to the PDF path.
    pub(crate) fn present_stock<E>(&self, root: &Node<'_>, submit: impl FnOnce() -> Result<(), E>)
        -> Option<Result<(), E>>
    {
        self.present(root, None, None, None, submit)
    }

    /// submit must present exactly root, synchronously. None means it never ran.
    pub(super) fn present<E>(&self, root: &Node<'_>, attempt: Option<&Arc<ZoomImage>>,
        wait: Option<(u64, &ServiceWake)>, wake: Option<&ServiceWake>,
        submit: impl FnOnce() -> Result<(), E>,
    ) -> Option<Result<(), E>> {
        let m = &self.mount;
        if m.phase.get() == Phase::Submitting { return None; }
        if attempt.is_some_and(|a| !a.credit.covers(a.request.id) || !Arc::ptr_eq(&a.credit.pool, &self.pool)) {
            m.proof.set(None);
            return None;
        }
        let actual = leaves(root, attempt.map(|a| &a.image));
        m.present(actual, attempt, wait.map(|(id, _)| id), self.pool.occupied.load(Ordering::Acquire),
            submit, || {
                if let Some(w) = wait.map(|(_, w)| w).or(wake) { self.pool.notify(w); }
            })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn ok() -> Result<(), ()> { Ok(()) }

    #[cfg(feature = "managed-document-editor")]
    fn replace_detail_with_library(failed: bool) {
        use crate::library::{Home, HomeAction, IndexedPages, Load, Page, PageLabel, Refresh, Tab};
        use native_ui::dsl::ControlPresentation;
        let mut home = Home::session(true);
        home.indexed = Some(IndexedPages::default());
        home.set_load(Refresh::Library, Load::Ready);
        home.reduce(HomeAction::SelectTab(Tab::Library));
        let draw = |home: &Home| home.scene(440, 900, 1.0, &[]);
        let query = draw(&home).page_query.unwrap();
        let page = Page { generation: 1, labels: vec![PageLabel {
            document_id: 12, caption: "Guide".into(), name: "Guide, PDF".into(),
        }], more: false };
        home.finish_indexed_page(query, if failed { Err(()) } else { Ok(page) });
        let library = draw(&home);
        fn controls(n: &Node<'_>, named: &mut bool, status: &mut bool) {
            match n.content {
                Content::Frame { children } | Content::PassThroughFrame { children } =>
                    children.iter().for_each(|c| controls(c, named, status)),
                Content::Presented(ControlPresentation::NamedButton(b)) =>
                    *named |= matches!(b.caption(), "Retry" | "Guide"),
                Content::AndroidPoliteStatus { text } => *status |= text == "Library results couldn't be updated.",
                _ => {}
            }
        }
        let ledger = Ledger::<()>::default();
        let crop = Arc::new(());
        let held = Arc::downgrade(&crop);
        assert_eq!(ledger.present(Leaves::Exact, Some(&crop), None, true, ok, || {}), Some(Ok(())));
        drop(crop);
        library.with_node(|root| {
            let (mut named, mut status) = (false, false);
            controls(root, &mut named, &mut status);
            assert!(named && status == failed, "test must traverse the actual indexed Library controls");
            let scene = leaves(root, None);
            // A host rejection must keep the old crop alive; only the successful retry retires it.
            assert_eq!(ledger.present(scene, None, None, true, || Err::<(), _>(1), || {}), Some(Err(1)),
                "the Library replacement was never submitted");
            assert!(held.upgrade().is_some() && ledger.needs_empty());
            assert_eq!(ledger.present(scene, None, None, true, ok, || {}), Some(Ok(())));
            assert!(held.upgrade().is_none() && !ledger.needs_empty());
        });
    }

    #[cfg(feature = "managed-document-editor")]
    #[test]
    fn populated_library_can_replace_a_mounted_pdf_detail() { replace_detail_with_library(false); }

    #[cfg(feature = "managed-document-editor")]
    #[test]
    fn failed_library_can_replace_a_mounted_pdf_detail() { replace_detail_with_library(true); }

    #[test]
    fn opaque_stock_submits_only_when_unguarded_and_never_certifies_blank() {
        let m = Ledger::<()>::default();
        let calls = Cell::new(0);
        let submit = || { calls.set(calls.get() + 1); Ok::<_, ()>(()) };
        let opaque = Leaves::Rejected;
        m.proof.set(Some(7));
        assert_eq!(m.present(opaque, None, None, false, submit, || panic!()), Some(Ok(())));
        assert_eq!(m.proof.get(), None);
        assert_eq!(m.present(opaque, None, Some(8), false, submit, || panic!()), None);
        assert_eq!(m.present(opaque, None, None, true, submit, || panic!()), None);
        let crop = Arc::new(());
        assert_eq!(m.present(opaque, Some(&crop), None, false, submit, || panic!()), None);
        assert_eq!(m.present(Leaves::Exact, Some(&crop), None, true, ok, || panic!()), Some(Ok(())));
        assert_eq!(m.present(opaque, None, None, false, submit, || panic!()), None);
        assert_eq!(m.present(Leaves::Empty, None, None, true, || Err::<(), _>(1), || {}), Some(Err(1)));
        assert_eq!(m.present(opaque, None, None, false, submit, || panic!()), None);
        assert_eq!(calls.get(), 1);
        assert!(m.needs_empty() && m.proof.get().is_none());
    }

    #[test]
    fn pending_is_not_mounted_and_a_stock_bitmap_never_certifies_a_wait() {
        let m = Ledger::<()>::default();
        let edges = Cell::new(0);
        let notify = || edges.set(edges.get() + 1);
        for (actual, occupied, expected) in [
            (Leaves::Empty, true, None), (Leaves::Other, false, None),
            (Leaves::Empty, false, Some(3)), (Leaves::Empty, false, Some(3)),
            (Leaves::Other, false, None),
        ] {
            assert_eq!(m.present(actual, None, Some(3), occupied, ok, notify), Some(Ok(())));
            assert_eq!(m.proof.get(), expected);
            assert!(!m.needs_empty());
        }
        assert_eq!(edges.get(), 1);
    }

    #[test]
    fn unwind_on_same_crop_keeps_one_pin_and_spent_wait_cannot_rearm() {
        let m = Ledger::default();
        let image = Arc::new(());
        let other = Arc::new(());
        m.spent.set(Some(4));
        assert_eq!(m.present(Leaves::Exact, Some(&image), None, true, ok, || {}), Some(Ok(())));
        assert_eq!(m.present(Leaves::Exact, Some(&other), None, true, ok, || panic!()), None);
        let unwind = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            m.present(Leaves::Exact, Some(&image), None, true, || -> Result<(), ()> {
                panic!("host lost")
            }, || {})
        }));
        assert!(unwind.is_err() && Arc::strong_count(&image) == 2);
        assert_eq!(m.present(Leaves::Exact, Some(&image), None, true, ok, || panic!()), None);
        assert_eq!(m.present(Leaves::Empty, None, None, true, ok, || {}), Some(Ok(())));
        assert_eq!(Arc::strong_count(&image), 1);
        assert_eq!(m.present(Leaves::Empty, None, Some(4), false, ok, || panic!()), Some(Ok(())));
        assert!(m.proof.get().is_none());
    }

    #[test]
    fn lost_crop_ack_skips_stock_and_pins_until_real_empty_success() {
        let m = Ledger::default();
        let image = Arc::new(());
        let old = Arc::downgrade(&image);
        assert_eq!(m.present(Leaves::Exact, Some(&image), None, true, || {
            assert_eq!(m.present(Leaves::Empty, None, Some(9), true, ok, || panic!()), None);
            Err::<(), _>(1)
        }, || {}), Some(Err(1)));
        drop(image);
        assert_eq!(m.present(Leaves::Other, None, None, true, || -> Result<(), ()> { panic!() }, || panic!()), None);
        assert_eq!(m.present(Leaves::Empty, None, None, true, || Err::<(), _>(2), || panic!()), Some(Err(2)));
        assert!(m.needs_empty() && old.upgrade().is_some());
        assert_eq!(m.present(Leaves::Empty, None, Some(9), true, ok, || {}), Some(Ok(())));
        assert!(m.proof.get().is_none() && old.upgrade().is_none());
    }
}
