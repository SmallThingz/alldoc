use super::publish;
use std::{cell::Cell, fs::File, sync::{Arc, Mutex, atomic::{AtomicBool, AtomicUsize, Ordering}, mpsc::sync_channel}};

struct Receipt { file: Option<File>, dropped: Arc<AtomicUsize> }
impl Receipt {
    fn new(file: bool, dropped: &Arc<AtomicUsize>) -> Self {
        Self { file: file.then(|| File::open("/dev/null").unwrap()), dropped: dropped.clone() }
    }
}
impl Drop for Receipt {
    fn drop(&mut self) {
        drop(self.file.take()); // actual owned descriptor closes before the observable drop receipt
        self.dropped.fetch_add(1, Ordering::SeqCst);
    }
}

#[test]
fn receipt_precedes_wake_and_no_mailbox_lock_crosses_the_signal() {
    let out = Mutex::new(None);
    assert!(publish(&out, 19, || true, || {
        assert_eq!(out.try_lock().unwrap().take(), Some(19));
        true
    }));
    assert!(out.lock().unwrap().is_none());
}

#[test]
fn failed_signal_drops_its_file_without_retry_or_stranded_receipt() {
    let out = Mutex::new(None);
    let dropped = Arc::new(AtomicUsize::new(0));
    let calls = Cell::new(0);
    assert!(!publish(&out, Receipt::new(true, &dropped), || true, || {
        calls.set(calls.get() + 1); assert!(out.try_lock().unwrap().is_some()); false
    }));
    assert_eq!(calls.get(), 1);
    assert_eq!(dropped.load(Ordering::SeqCst), 1);
    assert!(out.lock().unwrap().is_none());
}

#[test]
fn withdrawal_at_each_publication_fence_never_signals_or_leaves_a_file() {
    for withdrawn_at in 1..=3 {
        let out = Mutex::new(None);
        let checks = Cell::new(0);
        let dropped = Arc::new(AtomicUsize::new(0));
        assert!(!publish(&out, Receipt::new(true, &dropped), || {
            checks.set(checks.get() + 1); checks.get() < withdrawn_at
        }, || panic!("withdrawn flow must not signal")));
        assert_eq!(checks.get(), withdrawn_at);
        assert!(out.lock().unwrap().is_none());
        assert_eq!(dropped.load(Ordering::SeqCst), 1);
    }
}

#[test]
fn occupied_mailbox_keeps_the_original_receipt_and_drops_only_the_new_one() {
    let original = Arc::new(AtomicUsize::new(0));
    let rejected = Arc::new(AtomicUsize::new(0));
    let out = Mutex::new(Some(Receipt::new(true, &original)));
    assert!(!publish(&out, Receipt::new(true, &rejected), || true, || panic!("occupied")));
    assert_eq!(original.load(Ordering::SeqCst), 0);
    assert_eq!(rejected.load(Ordering::SeqCst), 1);
    drop(out.lock().unwrap().take());
    assert_eq!(original.load(Ordering::SeqCst), 1);
}

#[test]
fn canceled_a_late_file_or_error_cannot_publish_or_remove_b() {
    use std::{io::{Read, Write}, os::unix::net::UnixStream};
    // Actual application publication helper, real threads/mailboxes/descriptors/sockets.
    // Not Android I/O, a real provider, or the mounted-editor A/B acceptance case.
    for file in [true, false] {
        let a = Mutex::new(None);
        let b = Mutex::new(None);
        let current_a = AtomicBool::new(true);
        let dropped_a = Arc::new(AtomicUsize::new(0));
        let dropped_b = Arc::new(AtomicUsize::new(0));
        let (mut receive_a, mut wake_a) = UnixStream::pair().unwrap();
        let (mut receive_b, mut wake_b) = UnixStream::pair().unwrap();
        receive_a.set_nonblocking(true).unwrap(); receive_b.set_nonblocking(true).unwrap();
        let (entered, blocked) = sync_channel(0);
        let (release, continue_a) = sync_channel(0);
        std::thread::scope(|s| {
            let (a, current_a, dropped_a) = (&a, &current_a, &dropped_a);
            let late = s.spawn(move || {
                // The controlled boundary returns either a real owned File or an error.
                let result = if file { Ok(Receipt::new(true, dropped_a)) } else { Err("late A read error") };
                entered.send(()).unwrap(); continue_a.recv().unwrap();
                assert!(!publish(a, result, || current_a.load(Ordering::Acquire),
                    || wake_a.write_all(&[1]).is_ok()));
            });
            blocked.recv().unwrap(); current_a.store(false, Ordering::Release);
            assert!(publish(&b, Ok::<_, &str>(Receipt::new(true, &dropped_b)), || true,
                || wake_b.write_all(&[1]).is_ok()));
            release.send(()).unwrap(); late.join().unwrap();
            assert!(a.lock().unwrap().is_none());
            assert!(b.lock().unwrap().as_ref().unwrap().is_ok());
            assert_eq!(dropped_a.load(Ordering::SeqCst), usize::from(file));
            assert_eq!(dropped_b.load(Ordering::SeqCst), 0);
            let mut byte = [0];
            // A's writer exited; EOF proves it wrote no stale notification.
            assert_eq!(receive_a.read(&mut byte).unwrap(), 0);
            assert_eq!(receive_b.read(&mut byte).unwrap(), 1); assert_eq!(byte, [1]);
            assert_eq!(receive_b.read(&mut byte).unwrap_err().kind(), std::io::ErrorKind::WouldBlock);
        });
        drop(b.lock().unwrap().take());
        assert_eq!(dropped_b.load(Ordering::SeqCst), 1);
    }
}

#[test]
fn failed_signal_after_ui_consumption_does_not_republish_the_result() {
    let out = Mutex::new(None);
    assert!(!publish(&out, 23, || true, || { assert_eq!(out.try_lock().unwrap().take(), Some(23)); false }));
    assert!(out.lock().unwrap().is_none());
}

#[test]
fn resume_state_install_during_proof_query_survives_later_pause() {
    let state = super::ResumeState::default();
    assert!(state.pending());
    assert!(state.current(|| true));
    assert!(!state.current(|| false));
    assert!(state.current(|| { assert!(state.install()); false }));
    assert!(!state.pending());
    assert!(state.current(|| panic!("installed Reader must not query a retired pending proof")));
    assert!(!state.install()); // no second result can be installed
}

#[test]
fn resume_state_retirement_wins_over_a_previously_live_proof() {
    let state = super::ResumeState::default();
    assert!(!state.current(|| { state.retire(); true }));
    assert!(!state.install());
    assert!(!state.current(|| panic!("retired flow must not query")));
}

#[test]
fn resume_state_installed_reader_remains_subject_to_ordinary_retirement() {
    let state = super::ResumeState::default();
    assert!(state.install());
    assert!(state.current(|| false));
    state.retire();
    assert!(!state.current(|| true));
    assert!(!state.install());
}
