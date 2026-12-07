use super::Signals;
use super::super::super::mailbox::Inbox;
use super::DraftAvailability::{Absent, Present};
use std::sync::Arc;
    #[test]
    fn failed_original_callback_wake_removes_receipt_and_never_retries() {
        use std::sync::atomic::{AtomicUsize, Ordering};
        let (inbox, publisher) = Inbox::new();
        let current = publisher.clone(); let calls = Arc::new(AtomicUsize::new(0));
        let n = calls.clone();
        let signal = Signals::new(move || current.current(),
            move |value| publisher.publish(value, || { n.fetch_add(1, Ordering::Relaxed); false }));
        assert!(!signal.publish(1)); assert_eq!(inbox.take(), None);
        assert!(!signal.publish(2)); assert_eq!(calls.load(Ordering::Relaxed), 1);
        assert!(!signal.current());
    }
    #[test]
    fn actual_callback_after_home_retirement_cannot_inherit_the_replacement() {
        let (a, pa) = Inbox::new(); let ca = pa.clone();
        let original = Signals::new(move || ca.current(),
            move |value| pa.publish(value, || true));
        assert!(original.publish(1)); drop(a);
        let (b, pb) = Inbox::new(); let cb = pb.clone();
        let replacement = Signals::new(move || cb.current(),
            move |value| pb.publish(value, || true));
        assert!(replacement.publish(0));
        for late in [1, 2] { assert!(!original.publish(late)); }
        original.retire(); assert_eq!(b.take(), Some(Absent)); assert!(replacement.current());
    }
