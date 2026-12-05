//! Terminal open failures carry display text and a single route-scoped action, not an openable target.
use native_ui::{IRect, dsl::{ActionId, Node}, ui};
use std::sync::atomic::{AtomicU32, Ordering};

#[derive(Debug)]
pub(crate) struct OpenFailure {
    message: &'static str,
    choose: Option<ActionId>,
}

impl OpenFailure {
    pub(super) fn new(message: &'static str) -> Self {
        // Below reader selection (0x1000_0000) and above the fixed paging controls.
        // Never recycle a button from a prior failure, even when starting a fresh pick fails inline.
        static NEXT: AtomicU32 = AtomicU32::new(0x0100_0000);
        let choose = NEXT.fetch_update(Ordering::Relaxed, Ordering::Relaxed, |id|
            (id < 0x0200_0000).then(|| id + 1)).ok().map(ActionId);
        Self { message, choose }
    }

    pub(super) fn message(&self) -> &'static str { self.message }
    pub(crate) fn chooses(&self, action: ActionId) -> bool { self.choose == Some(action) }

    pub(crate) fn with_node<R>(&self, bounds: IRect, density: f32, back: ActionId,
        submit: impl FnOnce(&Node<'_>) -> R) -> R {
        let rows = if self.choose.is_some() { 3 } else { 2 };
        let h = (bounds.bottom / rows).min((80.0 * density) as i32);
        let slot = |n| IRect::new(0, n * h, bounds.right, (n + 1) * h);
        let reason = ui!(text(slot(0), None, self.message));
        let home = ui!(button(slot(rows - 1), None, "Back to Home", back, true));
        if let Some(action) = self.choose {
            let controls = [reason, ui!(button(slot(1), None, "Choose another document", action, true)), home];
            submit(&ui!(frame(bounds, None, &controls)))
        } else {
            let controls = [reason, home];
            submit(&ui!(frame(bounds, None, &controls)))
        }
    }
}

#[cfg(test)]
mod tests {
    use super::super::*;
    use crate::{BACK_TO_HOME, Home, HomeEffect, Route, Shell};
    use native_ui::app::{AppEvent, WindowMetrics};
    use smallthingz_native_ui::alldoc::ReaderPalette;
    use std::{fs::File, io::Write, os::fd::OwnedFd};

    fn item(shell: &Shell, label: &str) -> Option<Option<native_ui::dsl::ActionId>> {
        use native_ui::dsl::{ActionId, Content, Node};
        fn find(root: &Node<'_>, label: &str) -> Option<Option<ActionId>> {
            match root.content {
                Content::Text { text } if text == label => Some(None),
                Content::Button { label: title, action, enabled: true, .. } if title == label => Some(Some(action)),
                Content::Frame { children } => children.iter().find_map(|c| find(c, label)),
                _ => None,
            }
        }
        shell.with_node(ReaderPalette::Inherit, |root| find(root, label)).flatten()
    }
    fn action(shell: &Shell, label: &str) -> Option<native_ui::dsl::ActionId> {
        item(shell, label).flatten()
    }

    // Substitute only for the provider and worker transport: Shell::ready performs
    // the real OpenRead receipt check, consumes the parser reply and commits Recents.
    struct Attempt {
        uri: ContentUri,
        ticket: Ticket,
        work: Receiver<Work>,
        mailbox: Arc<Mutex<Option<Reply>>>,
        stop: Arc<Stop>,
    }
    impl Attempt {
        fn choose(shell: &mut Shell, action: native_ui::dsl::ActionId, expected: Option<&ContentUri>,
                  selected: &ContentUri) -> Self {
            let mut attempt = None;
            shell.reduce(AppEvent::Action(action), |target| {
                assert!(target.as_ref() == expected);
                let mut owner = PlatformOwner::new().unwrap();
                let pick = owner.request(Command::PickDocument).unwrap();
                let (pick, Command::PickDocument) = owner.dispatch(pick).unwrap() else { panic!("not a fresh pick") };
                let selection = Selection { target: SafTarget::Document(selected.clone()), read: OfferedRead::Temporary };
                let Ok(Ok(Receipt::Selected(Selection { target: SafTarget::Document(uri), .. }))) =
                    owner.receive(HostReply { ticket: pick, result: Ok(Receipt::Selected(selection)) })
                    else { panic!("selection was not accepted") };
                let recent = Recent::Selecting(target);
                assert!(recent.accepts_selection(&uri));
                let effect = owner.request(Command::OpenRead(uri)).unwrap();
                let (ticket, Command::OpenRead(uri)) = owner.dispatch(effect).unwrap() else { panic!("not a read") };
                let (tx, work) = sync_channel(1);
                let mailbox = Arc::new(Mutex::new(None));
                let stop = Arc::new(Stop::default());
                let live = Live {
                    #[cfg(feature = "external-pdf-zoom")]
                    zoom: Default::default(),
                    owner, phase: Phase::Opening(ticket), stop: stop.clone(),
                    recent, work: tx, replies: Arc::downgrade(&mailbox) };
                attempt = Some(Self { uri, ticket, work, mailbox, stop });
                Some(Route::External(Flow(Ok(live))))
            });
            attempt.expect("no fresh chooser activation")
        }
        fn supply(&self, shell: &mut Shell, bytes: &[u8]) {
            let (read, mut write) = std::io::pipe().unwrap();
            write.write_all(bytes).unwrap();
            drop(write);
            let file = ReadResource::from_read_only_file(File::from(OwnedFd::from(read)));
            *self.mailbox.lock().unwrap() = Some(Reply::Open(HostReply { ticket: self.ticket,
                result: Ok(Receipt::Opened(self.uri.clone(), file)) }));
            assert!(!shell.ready().is_empty());
            let Work::Parse(t, resource) = self.work.try_recv().unwrap() else { panic!("expected parse") };
            assert_eq!(t, self.ticket);
            #[cfg(feature = "external-pdf-reader")]
            let reply = parse(t, resource, &mut || false, |_, _| panic!("not a PDF"));
            #[cfg(not(feature = "external-pdf-reader"))]
            let reply = Reply::Parse(t, semantic(resource, &mut || false));
            *self.mailbox.lock().unwrap() = Some(reply);
            assert!(!shell.ready().is_empty());
        }
    }

    #[test]
    fn failed_repick_can_choose_a_different_document_without_replaying_the_row() {
        const CHOOSE: &str = "Choose another document";
        let mut shell = Shell { home: Home::session(true), ..Shell::default() };
        let first = ContentUri::parse("content://test/document/one").unwrap();
        let second = ContentUri::parse("content://test/document/two").unwrap();
        shell.home.record_session_open(first.clone(), Some("Earlier.rtf".into()), "Unnamed document");
        shell.update(AppEvent::Opened(WindowMetrics::new(480, 920)));
        let row = action(&shell, "Recent 1 · Select again: Earlier.rtf").unwrap();
        let bad = Attempt::choose(&mut shell, row, Some(&first), &first);
        assert!(action(&shell, CHOOSE).is_none()); // open in flight
        let mut malformed = [0u8; 64];
        malformed[..4].copy_from_slice(b"PK\x03\x04"); // routed ZIP, no end record
        bad.supply(&mut shell, &malformed);
        assert!(bad.stop.is_cancelled());
        assert!(matches!(bad.work.try_recv(), Err(std::sync::mpsc::TryRecvError::Disconnected)));
        assert_eq!(item(&shell, "Missing ZIP end record"), Some(None));
        assert_eq!(action(&shell, "Back to Home"), Some(BACK_TO_HOME));
        let old = action(&shell, CHOOSE).unwrap();

        // An inline launch failure must not make an already queued tap current again.
        shell.reduce(AppEvent::Action(old), |expected| {
            assert!(expected.is_none());
            Some(Route::External(Flow(Err(OpenFailure::new(UNAVAILABLE)))))
        });
        let fresh = action(&shell, CHOOSE).unwrap();
        assert_ne!(fresh, old);
        assert!(shell.reduce(AppEvent::Action(old), |_| panic!("stale action")).is_empty());
        let good = Attempt::choose(&mut shell, fresh, None, &second);
        assert_ne!(bad.ticket, good.ticket);
        assert!(shell.reduce(AppEvent::Action(fresh), |_| panic!("duplicate launch")).is_empty());
        good.supply(&mut shell, br"{\rtf1 New page}");
        assert!(matches!(&shell.route, Route::Reader(_)));
        assert!(action(&shell, CHOOSE).is_none());
        shell.update(AppEvent::Action(BACK_TO_HOME));
        assert!(action(&shell, "Recent 2 · Select again: Unnamed document").is_some());
        assert!(action(&shell, "Recent 1 · Select again: Earlier.rtf").is_some());
        assert!(action(&shell, "Recent 3 · Select again: Unnamed document").is_none());
    }

    #[test]
    fn no_current_service_is_not_a_success_or_a_saved_retry() {
        let mut shell = Shell::default();
        shell.update(AppEvent::Opened(WindowMetrics::new(480, 920)));
        shell.route = Route::External(Flow(Err(OpenFailure::new(UNAVAILABLE))));
        let choose = action(&shell, "Choose another document").unwrap();
        shell.reduce(AppEvent::Action(choose), |expected| { assert!(expected.is_none()); None });
        assert!(matches!(shell.route, Route::NeedsHost(HomeEffect::OpenPicker)));
        assert!(shell.reduce(AppEvent::Action(choose), |_| panic!("replayed activation")).is_empty());
        shell.update(AppEvent::Action(BACK_TO_HOME));
        assert!(matches!(shell.route, Route::Home(_)));
    }
}
