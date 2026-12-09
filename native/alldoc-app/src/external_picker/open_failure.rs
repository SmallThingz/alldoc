//! Terminal open failures carry display text and presentation-scoped actions, not an openable target.
use crate::status_layout::StatusLayout as Layout;
use native_ui::{IRect, dsl::{ActionId, Node}, layout::LayoutDirection, ui};
use std::{cell::Cell, sync::atomic::{AtomicU32, Ordering}};

const PICK: &str = "Choose another document";
const HOME: &str = "Back to Home";
const TITLE: &str = "Couldn’t open document";

#[derive(Debug)]
pub(crate) struct OpenFailure {
    message: &'static str,
    /// The displayed terminal error may leave for Home, never replay the failed open.
    pub(crate) back: Option<std::num::NonZeroU32>,
    /// Only the current successfully presented Choose, not a remembered selection.
    offered: Cell<Option<ActionId>>,
    home: Cell<Option<ActionId>>,
}

fn reserve_choose(next: &AtomicU32) -> Option<ActionId> {
    next.fetch_update(Ordering::Relaxed, Ordering::Relaxed, |id|
        (id < 0x0200_0000).then(|| id + 1)).ok().map(ActionId)
}

impl OpenFailure {
    pub(super) fn new(message: &'static str) -> Self {
        Self { message, back: None, offered: Cell::new(None), home: Cell::new(None) }
    }

    pub(super) fn returning_home(message: &'static str) -> Self {
        Self { back: crate::platform_contract::new_back_owner(), ..Self::new(message) }
    }

    pub(super) fn message(&self) -> &'static str { self.message }
    pub(super) fn home_action(&self) -> Option<ActionId> { self.home.get() }
    pub(crate) fn chooses(&self, action: ActionId) -> bool { self.offered.get() == Some(action) }

    pub(crate) fn remeasure(&self, bounds: IRect, density: f32, font: f32) {
        // Withdraw before the next frame, including a shrink/grow with no
        // intermediate successful presentation. Continuing offers keep their ID.
        let layout = Layout::new(bounds, density, font, true, Some(self.message));
        if layout.choose.is_none() { self.offered.set(None); }
        if layout.home.is_none() { self.home.set(None); }
    }

    pub(crate) fn with_node<E>(&self, bounds: IRect, density: f32, font: f32, direction: LayoutDirection,
        submit: impl FnOnce(&Node<'_>) -> Option<Result<(), E>>,
    ) -> Option<Result<(), E>> {
        // Separate from Home's selections and the PDF-page Retry range.
        // An omitted/failed/skipped offer cannot be revived by a later render.
        static NEXT: AtomicU32 = AtomicU32::new(0x0100_0000);
        let previous = self.offered.take();
        let mut layout = Layout::new(bounds, density, font, true, Some(self.message));
        let offer = layout.choose.and_then(|_| previous.or_else(|| reserve_choose(&NEXT)));
        if layout.choose.is_some() && offer.is_none() {
            layout = Layout::new(bounds, density, font, false, Some(self.message));
        }
        let previous_home = self.home.take();
        let home = layout.home.and_then(|_| previous_home.or_else(|| super::document_home_action().ok()));
        let result = self.scene(bounds, layout.in_direction(bounds.right.max(0), direction), offer, home, submit);
        if matches!(result, Some(Ok(()))) {
            self.offered.set(offer);
            self.home.set(home);
        }
        result
    }

    /// A read-only projection cannot mint, confirm or withdraw an action.
    pub(crate) fn preview<R>(&self, bounds: IRect, density: f32, font: f32, direction: LayoutDirection,
        submit: impl FnOnce(&Node<'_>) -> R,
    ) -> R {
        let offer = self.offered.get();
        let layout = Layout::new(bounds, density, font, offer.is_some(), Some(self.message)).in_direction(bounds.right.max(0), direction);
        self.scene(bounds, layout, offer, self.home.get(), submit)
    }

    fn scene<R>(&self, bounds: IRect, layout: Layout, offer: Option<ActionId>, back: Option<ActionId>,
        submit: impl FnOnce(&Node<'_>) -> R,
    ) -> R {
        use native_ui::dsl::Content;
        const EMPTY: IRect = IRect::new(0, 0, 0, 0);
        fn slot<'a>(bounds: IRect, child: &'a Node<'a>) -> Node<'a> {
            Node { bounds, background: None,
                content: Content::PassThroughFrame { children: std::slice::from_ref(child) } }
        }
        let local = |r: IRect| IRect::new(0, 0, r.right - r.left, r.bottom - r.top);
        let button = |bounds, label, action: Option<ActionId>| {
            ui!(button(local(bounds), None, label, action.unwrap_or(ActionId(0)), action.is_some()))
        };
        // Android retains a panel only while its child kinds and counts match.
        // Keep each recovery action in its own slot; collapse unoffered slots
        // to INVISIBLE, which excludes their descendants from keys and accessibility.
        let title = layout.title.unwrap_or(EMPTY);
        let pick = layout.choose.filter(|_| offer.is_some()).unwrap_or(EMPTY);
        let home = layout.home.filter(|_| back.is_some()).unwrap_or(EMPTY);
        let heading = ui!(text(local(title), None, TITLE));
        let choose_button = button(pick, PICK, offer.filter(|_| layout.choose.is_some()));
        let home_button = button(home, HOME, back.filter(|_| layout.home.is_some()));
        // Only the terminal reason is live. Reflow must not announce the title or move focus.
        #[cfg(feature = "managed-document-editor")]
        let reason = Node { bounds: layout.reason, background: None,
            content: Content::AndroidPoliteStatus { text: self.message } };
        #[cfg(not(feature = "managed-document-editor"))]
        let reason = ui!(text(layout.reason, None, self.message));
        let children = [slot(title, &heading), reason,
            slot(pick, &choose_button), slot(home, &home_button)];
        submit(&ui!(frame(bounds, None, &children)))
    }
}

#[cfg(test)]
mod tests {
    use super::super::*;
    use super::{HOME, PICK, reserve_choose};
    use crate::{BACK_TO_HOME, Home, HomeEffect, Route, Shell};
    use native_ui::{IRect, app::{AppEvent, WindowMetrics}, dsl::ActionId, layout::LayoutDirection::LeftToRight};
    use smallthingz_native_ui::alldoc::ReaderPalette;
    use std::{fs::File, io::Write, os::fd::OwnedFd, sync::atomic::AtomicU32};

    fn failure_reason<'a>(node: &native_ui::dsl::Node<'a>) -> Option<&'a str> {
        use native_ui::dsl::Content;
        match node.content {
            #[cfg(feature = "managed-document-editor")]
            Content::AndroidPoliteStatus { text } => Some(text),
            #[cfg(not(feature = "managed-document-editor"))]
            Content::Text { text } => Some(text),
            _ => None,
        }
    }

    /// Visible leaves in window coordinates, including the offset introduced by each slot.
    fn visible_leaves<'a>(root: &'a native_ui::dsl::Node<'a>) -> Vec<(IRect, &'a native_ui::dsl::Node<'a>)> {
        use native_ui::dsl::Content;
        let Content::Frame { children } = root.content else { panic!("failure frame") };
        children.iter().filter_map(|n| match n.content {
            Content::PassThroughFrame { children: [leaf] } => {
                let r = n.bounds;
                assert_eq!(leaf.bounds, IRect::new(0, 0, r.right - r.left, r.bottom - r.top));
                if r.right == r.left || r.bottom == r.top {
                    assert!(!matches!(leaf.content, Content::Button { enabled: true, .. }));
                    None
                } else { Some((r, leaf)) }
            }
            _ if failure_reason(n).is_some() => Some((n.bounds, n)),
            _ => panic!("unexpected recovery slot"),
        }).collect()
    }

    fn item(shell: &Shell, label: &str) -> Option<Option<native_ui::dsl::ActionId>> {
        use native_ui::dsl::{ActionId, Content, Node};
        fn find(root: &Node<'_>, label: &str) -> Option<Option<ActionId>> {
            match root.content {
                _ if failure_reason(root) == Some(label) => Some(None),
                Content::Text { text } if text == label => Some(None),
                Content::Button { label: title, action, enabled: true, .. } if title == label => Some(Some(action)),
                Content::Frame { children } => children.iter().find_map(|c| find(c, label)),
                Content::PassThroughFrame { children } if root.bounds.right > root.bounds.left && root.bounds.bottom > root.bounds.top =>
                    children.iter().find_map(|c| find(c, label)),
                _ => None,
            }
        }
        let mut found = None;
        // Same terminal presentation boundary as Shell::view. This test host
        // acknowledges the declaration; it does not simulate native layout.
        if shell.present_open_failure(|root| {
            found = find(root, label);
            Some(Ok::<(), ()>(()))
        }).is_some() { return found; }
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
                let crate::OpenRequest::Picker(target) = target else { panic!("expected picker"); };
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
                    #[cfg(feature = "managed-document-editor")]
                    incoming: None,
                    #[cfg(feature = "external-pdf-zoom")]
                    zoom: Default::default(),
                    owner, phase: Phase::Opening(Loading::internal(ticket).unwrap()), stop: stop.clone(),
                    recent, work: tx, replies: Arc::downgrade(&mailbox) };
                attempt = Some(Self { uri, ticket, work, mailbox, stop });
                Some(Route::External(Flow(Ok(live))))
            });
            attempt.expect("no fresh chooser activation")
        }
        fn begin_parse(&self, shell: &mut Shell, bytes: &[u8]) -> ReadResource {
            let opening_home = action(shell, HOME).unwrap();
            let (read, mut write) = std::io::pipe().unwrap();
            write.write_all(bytes).unwrap();
            drop(write);
            let file = ReadResource::from_read_only_file(File::from(OwnedFd::from(read)));
            *self.mailbox.lock().unwrap() = Some(Reply::Open(HostReply { ticket: self.ticket,
                result: Ok(Receipt::Opened(self.uri.clone(), file)) }));
            assert!(!shell.ready().is_empty());
            assert_eq!(action(shell, HOME), Some(opening_home), "parsing retains the visible escape");
            let Work::Parse(t, resource) = self.work.try_recv().unwrap() else { panic!("expected parse") };
            assert_eq!(t, self.ticket);
            resource
        }
        fn supply(&self, shell: &mut Shell, bytes: &[u8]) {
            let resource = self.begin_parse(shell, bytes);
            let t = self.ticket;
            #[cfg(feature = "external-pdf-reader")]
            let reply = parse(t, resource, &mut || false, |_, _| panic!("not a PDF"));
            #[cfg(not(feature = "external-pdf-reader"))]
            let reply = Reply::Parse(t, semantic(resource, &mut || false));
            *self.mailbox.lock().unwrap() = Some(reply);
            assert!(!shell.ready().is_empty());
        }
    }

    #[test]
    fn system_back_from_a_failed_open_only_leaves_its_own_visit() {
        let mut shell = Shell { home: Home::session(true), ..Shell::default() };
        shell.update(AppEvent::Opened(WindowMetrics::new(480, 920)));
        shell.route = Route::External(Flow(Err(OpenFailure::returning_home(UNAVAILABLE))));
        let first = shell.route_back_scope().expect("the failed open must offer system Back");
        shell.update(AppEvent::Resized(WindowMetrics::new(16, 16)));
        assert!(action(&shell, HOME).is_none()); // no room for a physical button
        assert_eq!(shell.route_back_scope(), Some(first));
        shell.route = Route::External(Flow(Err(OpenFailure::returning_home(UNAVAILABLE))));
        let second = shell.route_back_scope().unwrap();
        assert_ne!(first, second);
        assert!(shell.reduce(AppEvent::SystemBackCommitted(first), |_| panic!("stale Back opened a picker")).is_empty());
        assert_eq!(shell.route_back_scope(), Some(second));
        assert!(!shell.reduce(AppEvent::SystemBackCommitted(second), |_| panic!("Back opened a picker")).is_empty());
        assert!(matches!(shell.route, Route::Home(_)));
        assert!(shell.route_back_scope().is_none());
        // An incoming VIEW/SEND belongs to its external caller, even with the same error text.
        shell.route = Route::External(Flow(Err(OpenFailure::new(UNAVAILABLE))));
        assert!(shell.route_back_scope().is_none());
        assert!(shell.reduce(AppEvent::SystemBackCommitted(second), |_| panic!("Back replayed")).is_empty());
    }

    #[test]
    fn pending_read_keeps_a_full_back_target_across_resize_direction_and_large_text() {
        use native_ui::{app::WindowConfiguration, dsl::Content, layout::LayoutDirection::*};

        let mut shell = Shell { home: Home::session(true), ..Shell::default() };
        let uri = ContentUri::parse("content://test/document/pending").unwrap();
        shell.home.record_session_open(uri.clone(), Some("Pending.rtf".into()), "Unnamed document");
        shell.update(AppEvent::Opened(WindowMetrics::new(480, 920)));
        let row = action(&shell, "Recent 1 · Select again: Pending.rtf").unwrap();
        let attempt = Attempt::choose(&mut shell, row, Some(&uri), &uri);
        let back = action(&shell, HOME).unwrap();
        let scope = shell.route_back_scope();
        let slots = |shell: &Shell, status: &str| shell.with_node(ReaderPalette::Inherit, |root| {
            let Content::Frame { children: [reason, button] } = root.content else { panic!("status and Back") };
            assert!(matches!(reason.content, Content::Text { text } if text == status));
            assert!(matches!(button.content, Content::Button { label: HOME, action, enabled: true, .. } if action == back));
            (reason.bounds, button.bounds)
        }).unwrap();

        shell.update(AppEvent::Resized(WindowMetrics::new(400, 64)));
        let (reason, button) = slots(&shell, "Opening the selected document…");
        assert!(button.bottom - button.top >= 48 && button.right - button.left >= 48,
            "compact window has room for a full Back target: {button:?}");
        assert!(reason.right < button.left);
        assert!(!shell.update(AppEvent::HostLayoutDirection(Some(RightToLeft))).is_empty());
        let (rtl_reason, rtl_button) = slots(&shell, "Opening the selected document…");
        assert_eq!((rtl_button.left, rtl_button.right), (400 - button.right, 400 - button.left));
        assert!(rtl_button.right < rtl_reason.left);
        drop(attempt.begin_parse(&mut shell, b"still parsing"));
        assert_eq!(slots(&shell, "Reading the selected document…"), (rtl_reason, rtl_button));

        shell.update(AppEvent::Resized(WindowMetrics::new(400, 96)));
        let (reason, button) = slots(&shell, "Reading the selected document…");
        assert!(reason.bottom < button.top);
        let large = WindowConfiguration::new(1.0, 2.0, None);
        assert!(!shell.update(AppEvent::WindowConfiguration(large)).is_empty());
        let (reason, button) = slots(&shell, "Reading the selected document…");
        assert!(button.right < reason.left && button.bottom - button.top >= 64);
        assert!(shell.update(AppEvent::WindowConfiguration(large)).is_empty());
        // A pane too small for a touch target still exposes the escape.
        shell.update(AppEvent::Resized(WindowMetrics::new(17, 15)));
        let (reason, button) = slots(&shell, "Reading the selected document…");
        assert!(button.left < button.right && button.right <= reason.left && reason.right <= 17);
        assert_eq!(shell.route_back_scope(), scope);
        assert!(!shell.reduce(AppEvent::Action(back), |_| panic!("Back reopened picker")).is_empty());
        assert!(attempt.stop.is_cancelled() && matches!(shell.route, Route::Home(_)));
    }

    #[test]
    fn visible_back_cancels_the_current_read_before_and_after_parse_dispatch() {
        let mut shell = Shell { home: Home::session(true), ..Shell::default() };
        let uri = ContentUri::parse("content://test/document/pending").unwrap();
        shell.home.record_session_open(uri.clone(), Some("Pending.rtf".into()), "Unnamed document");
        shell.update(AppEvent::Opened(WindowMetrics::new(480, 920)));
        let row = "Recent 1 · Select again: Pending.rtf";
        let mut retired = None;
        for parsing in [false, true] {
            let pick = action(&shell, row).unwrap();
            let attempt = Attempt::choose(&mut shell, pick, Some(&uri), &uri);
            let back = action(&shell, HOME).unwrap();
            if parsing { drop(attempt.begin_parse(&mut shell, b"still parsing")); }
            for stale in [Some(BACK_TO_HOME), retired].into_iter().flatten() {
                assert!(shell.reduce(AppEvent::Action(stale), |_| panic!("unexpected chooser")).is_empty());
            }
            assert_eq!(action(&shell, HOME), Some(back));
            assert!(!shell.reduce(AppEvent::Action(back), |_| panic!("unexpected chooser")).is_empty());
            assert!(attempt.stop.is_cancelled());
            assert!(matches!(shell.route, Route::Home(_)));
            assert!(action(&shell, row).is_some());
            retired = Some(back);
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
        let loading_back = action(&shell, HOME).unwrap();
        let mut malformed = [0u8; 64];
        malformed[..4].copy_from_slice(b"PK\x03\x04"); // routed ZIP, no end record
        bad.supply(&mut shell, &malformed);
        assert!(bad.stop.is_cancelled());
        assert!(matches!(bad.work.try_recv(), Err(std::sync::mpsc::TryRecvError::Disconnected)));
        assert_eq!(shell.present_open_failure(|root| {
            let leaves = visible_leaves(root);
            assert_eq!(leaves.iter().filter_map(|(_, n)| failure_reason(n))
                .filter(|s| *s != super::TITLE).collect::<Vec<_>>(), ["Missing ZIP end record"]);
            Some(Ok::<(), ()>(()))
        }), Some(Ok(())));
        assert!(shell.route_back_scope().is_some(), "a failed internal parse must return to Home");
        let failed_back = action(&shell, HOME).unwrap();
        assert!(shell.reduce(AppEvent::Action(loading_back), |_| panic!("opened picker")).is_empty(),
            "queued loading Back dismissed the failure");
        let old = action(&shell, CHOOSE).unwrap();

        // An inline launch failure must not make an already queued tap current again.
        shell.reduce(AppEvent::Action(old), |expected| {
            assert!(matches!(expected, crate::OpenRequest::Picker(None)));
            Some(Route::External(Flow(Err(OpenFailure::new(UNAVAILABLE)))))
        });
        let replacement_back = action(&shell, HOME).unwrap();
        assert!(shell.update(AppEvent::Action(failed_back)).is_empty(),
            "queued Back from the malformed document dismissed its replacement");
        let fresh = action(&shell, CHOOSE).unwrap();
        assert_ne!(fresh, old);
        assert!(shell.reduce(AppEvent::Action(old), |_| panic!("stale action")).is_empty());
        let good = Attempt::choose(&mut shell, fresh, None, &second);
        assert_ne!(bad.ticket, good.ticket);
        assert!(shell.reduce(AppEvent::Action(fresh), |_| panic!("duplicate launch")).is_empty());
        let second_back = action(&shell, HOME).unwrap();
        assert_ne!(second_back, loading_back);
        assert!(shell.reduce(AppEvent::Action(loading_back), |_| panic!("opened picker")).is_empty());
        good.supply(&mut shell, br"{\rtf1 New page}");
        assert!(matches!(&shell.route, Route::Reader(_)));
        assert!(shell.reduce(AppEvent::Action(second_back), |_| panic!("opened picker")).is_empty(),
            "queued loading Back dismissed the final reader");
        for stale in [failed_back, replacement_back] {
            assert!(shell.update(AppEvent::Action(stale)).is_empty(), "failed open dismissed a new Reader");
        }
        assert!(action(&shell, CHOOSE).is_none());
        shell.update(AppEvent::Action(BACK_TO_HOME));
        assert!(action(&shell, "Recent 2 · Select again: Unnamed document").is_some());
        assert!(action(&shell, "Recent 1 · Select again: Earlier.rtf").is_some());
        assert!(action(&shell, "Recent 3 · Select again: Unnamed document").is_none());
    }

    #[test]
    fn terminal_failure_uses_roomy_stock_targets_and_keeps_the_exact_reason() {
        use native_ui::dsl::{Content, Node};
        fn active<'a>(node: &Node<'a>) -> Option<&'a str> {
            match node.content {
                Content::Button { label, enabled: true, .. } => Some(label),
                _ => None,
            }
        }
        let reason = "Missing ZIP end record";
        let failure = OpenFailure::new(reason);
        let mut last = None;
        for (w, h, density, font, shape) in [
            (700, 128, 1.0, 1.0, "pair"),
            (420, 128, 1.0, 1.0, "unequal"),
            (700, 128, 1.0, 2.0, "pair"),
            (480, 920, 1.0, 2.0, "stack"),
            (1400, 256, 2.0, 2.0, "pair"),
            (320, 128, 1.0, 2.0, "back"),
            (700, 64, 1.0, 1.0, "back"),
            (140, 250, 1.0, 1.0, "back"),
            (60, 72, 1.0, 1.0, "back"),
            (360, 48, 1.0, 1.0, "back"),
            (360, 36, 1.0, 1.0, "best"),
            (360, 12, 1.0, 1.0, "reason"),
        ] {
            let bounds = IRect::new(0, 0, w, h);
            assert_eq!(failure.with_node(bounds, density, font, LeftToRight, |root| {
                let children = visible_leaves(root);
                assert_eq!(failure_reason(children[0].1), Some(reason));
                for (i, (r, a)) in children.iter().enumerate() {
                    assert!(0 <= r.left && r.left < r.right && r.right <= w);
                    assert!(0 <= r.top && r.top < r.bottom && r.bottom <= h);
                    if active(a).is_some() {
                        let min = (48.0_f32 * density).ceil() as i32;
                        if shape == "best" {
                            assert!(r.right - r.left >= min && (24..min).contains(&(r.bottom - r.top)));
                        } else {
                            assert!(r.right - r.left >= min && r.bottom - r.top >= min);
                        }
                    }
                    assert!(children[..i].iter().all(|(b, _)| r.right <= b.left || b.right <= r.left
                        || r.bottom <= b.top || b.bottom <= r.top));
                }
                match shape {
                    "pair" | "unequal" | "stack" => {
                        assert_eq!(children.len(), 3);
                        assert_eq!(active(children[1].1), Some(PICK));
                        assert_eq!(active(children[2].1), Some(HOME));
                        assert_eq!(children[1].0.top == children[2].0.top, shape != "stack");
                        if shape == "unequal" {
                            assert_eq!((children[1].0.right, children[2].0.left), (240, 248));
                        }
                        if shape == "stack" {
                            for (r, _) in &children { assert_eq!((r.left, r.right), (0, w)); }
                        }
                        let Content::Button { action, .. } = children[1].1.content else { panic!("choose"); };
                        if let Some(last) = last { assert_eq!(action, last); }
                        last = Some(action);
                    }
                    "back" | "best" => {
                        assert_eq!(children.len(), 2);
                        assert_eq!(active(children[1].1), Some(HOME));
                    }
                    _ => assert_eq!(children.len(), 1),
                }
                Some(Ok::<(), ()>(()))
            }), Some(Ok(())));
        }
        assert!(!failure.chooses(last.unwrap()));
    }

    #[test]
    fn terminal_offer_requires_current_room_and_a_successful_submit() {
        use native_ui::app::WindowConfiguration;
        let mut shell = Shell::default();
        shell.update(AppEvent::Opened(WindowMetrics::new(700, 128)));
        shell.route = Route::External(Flow(Err(OpenFailure::new("Missing ZIP end record"))));
        // A preview without a host receipt does not create a chooser.
        assert!(shell.with_node(ReaderPalette::Inherit, |_| ()).is_some());
        assert!(matches!(&shell.route, Route::External(flow) if flow.failure().unwrap().offered.get().is_none()));
        let old = action(&shell, PICK).unwrap();

        let event = |d, font| AppEvent::WindowConfiguration(WindowConfiguration::new(d, font, None));
        assert!(!shell.reduce(event(1.0, 2.0), |_| panic!("font change opened a picker")).is_empty());
        assert_eq!(action(&shell, PICK), Some(old));
        shell.reduce(AppEvent::Resized(WindowMetrics::new(700, 420)), |_| panic!("resize opened a picker"));
        assert_eq!(action(&shell, PICK), Some(old)); // pair -> stack, still visible

        shell.reduce(AppEvent::Resized(WindowMetrics::new(700, 128)), |_| panic!("resize opened a picker"));
        assert!(!shell.reduce(event(1.0, 3.0), |_| panic!("font change opened a picker")).is_empty());
        assert!(shell.reduce(AppEvent::Action(old), |_| panic!("old offer after shrink")).is_empty());
        shell.update(event(1.0, 2.0));
        assert!(shell.reduce(AppEvent::Action(old), |_| panic!("old offer before new mount")).is_empty());
        let restored = action(&shell, PICK).unwrap();
        assert_ne!(old, restored);

        assert_eq!(shell.present_open_failure(|_| None::<Result<(), ()>>), Some(Ok(())));
        assert!(shell.reduce(AppEvent::Action(restored), |_| panic!("skipped mount kept offer")).is_empty());
        let after_skip = action(&shell, PICK).unwrap();
        assert_ne!(after_skip, restored);
        assert_eq!(shell.present_open_failure(|_| Some(Err("mount failed"))), Some(Err("mount failed")));
        assert!(shell.reduce(AppEvent::Action(after_skip), |_| panic!("failed mount kept offer")).is_empty());

        let before_density = action(&shell, PICK).unwrap();
        assert!(!shell.reduce(event(2.0, 2.0), |_| panic!("density change opened a picker")).is_empty());
        assert!(shell.reduce(AppEvent::Action(before_density), |_| panic!("hidden offer after density")).is_empty());
        shell.update(event(1.0, 1.0));
        let current = action(&shell, PICK).unwrap();
        let mut calls = 0;
        shell.reduce(AppEvent::Action(current), |expected| {
            calls += 1;
            assert!(matches!(expected, crate::OpenRequest::Picker(None))); // fresh selection, not a prior document/Retry
            None
        });
        assert!(shell.reduce(AppEvent::Action(current), |_| panic!("current offer repeated")).is_empty());
        assert_eq!(calls, 1);
        shell.update(AppEvent::Action(BACK_TO_HOME));
        assert!(matches!(shell.route, Route::Home(_)));
    }

    fn failure_controls(shell: &Shell, mount: bool) -> Vec<(IRect, Option<ActionId>)> {
        use native_ui::dsl::{Content, Node};
        let slots = |root: &Node<'_>| {
            visible_leaves(root).into_iter().map(|(r, n)| (r, match n.content {
                _ if failure_reason(n) == Some(UNAVAILABLE) => None,
                Content::Text { text: super::TITLE } => None,
                Content::Button { label: PICK | HOME, action, enabled: true, .. } => Some(action),
                _ => panic!("unexpected failure control"),
            })).collect()
        };
        if !mount { return shell.with_node(ReaderPalette::Inherit, slots).unwrap(); }
        let mut rendered = None;
        assert_eq!(shell.present_open_failure(|n| {
            rendered = Some(slots(n));
            Some(Ok::<(), ()>(()))
        }), Some(Ok(())));
        rendered.unwrap()
    }

    #[test]
    fn failed_open_mirrors_the_whole_row_when_the_window_starts_rtl() {
        use native_ui::layout::LayoutDirection::RightToLeft;
        let mut shell = Shell::default();
        shell.update(AppEvent::Opened(WindowMetrics::new(421, 128)));
        shell.update(AppEvent::HostLayoutDirection(Some(RightToLeft)));
        shell.route = Route::External(Flow(Err(OpenFailure::returning_home(UNAVAILABLE))));
        let slots = failure_controls(&shell, true);
        assert_eq!(slots.len(), 3);
        // 240px first action, 8px gap; physical Back takes the remaining 173px.
        assert_eq!((slots[1].0.left, slots[1].0.right, slots[2].0.left, slots[2].0.right),
            (181, 421, 0, 173), "recovery actions did not honor the current window direction");
        assert_eq!(failure_controls(&shell, false), slots); // preview uses identical window coordinates
        let back = slots[2].1.unwrap();
        assert!(!shell.update(AppEvent::Action(back)).is_empty());
        assert!(matches!(shell.route, Route::Home(_)));
    }

    #[test]
    fn failure_direction_change_redraws_without_replacing_actions_or_opening_a_picker() {
        use native_ui::layout::LayoutDirection::RightToLeft;
        // Paired controls, side-by-side reason/Back, stacked controls, and reason-only.
        for (w, h) in [(701, 128), (401, 63), (320, 640), (360, 12)] {
            let mut shell = Shell::default();
            shell.update(AppEvent::Opened(WindowMetrics::new(w, h)));
            shell.route = Route::External(Flow(Err(OpenFailure::new(UNAVAILABLE))));
            let ltr = failure_controls(&shell, true);
            let rtl = AppEvent::HostLayoutDirection(Some(RightToLeft));
            assert!(!shell.update(rtl).is_empty(), "no redraw when a failed open switched to RTL");
            assert!(shell.update(rtl).is_empty());
            let expected: Vec<_> = ltr.iter().map(|(r, action)| (
                IRect::new(w as i32 - r.right, r.top, w as i32 - r.left, r.bottom), *action
            )).collect();
            assert_eq!(failure_controls(&shell, false), expected);
            assert_eq!(failure_controls(&shell, true), expected);
            assert!(shell.route_back_scope().is_none(), "incoming caller still owns system Back");
            assert!(!shell.update(AppEvent::HostLayoutDirection(None)).is_empty());
            assert_eq!(failure_controls(&shell, true), ltr);
        }
    }

    #[test]
    fn roomy_failed_open_keeps_title_reason_and_actions_in_the_stock_lower_bands() {
        use native_ui::{app::WindowConfiguration, dsl::Content};
        let mut shell = Shell::default();
        shell.update(AppEvent::Opened(WindowMetrics::new(1080, 2400)));
        shell.update(AppEvent::WindowConfiguration(WindowConfiguration::new(2.625, 1.0, None)));
        shell.route = Route::External(Flow(Err(OpenFailure::returning_home("Could not open the PDF."))));
        assert_eq!(shell.present_open_failure(|root| {
            let leaves = visible_leaves(root);
            let [(title_box, title), (reason_box, reason), (pick_box, choose), (home_box, home)] = leaves.as_slice() else { panic!("missing stock open-error title"); };
            assert!(matches!(title.content, Content::Text { text: "Couldn’t open document" }));
            assert_eq!(failure_reason(reason), Some("Could not open the PDF."));
            assert!(matches!(choose.content, Content::Button { label: PICK, enabled: true, .. }));
            assert!(matches!(home.content, Content::Button { label: HOME, enabled: true, .. }));
            // Retained 1080x2400 stock frame: these are ink bands, not widget bounds.
            let contains_y = |r: &IRect, top, bottom| r.top <= top && bottom <= r.bottom;
            assert_eq!((title_box.left, reason_box.left), (63, 63));
            assert!(contains_y(title_box, 2011, 2067));
            assert!(contains_y(reason_box, 2137, 2169));
            assert!(contains_y(home_box, 2258, 2294));
            assert!(title_box.bottom < reason_box.top && reason_box.bottom < pick_box.top);
            assert!(pick_box.right < home_box.left);
            Some(Ok::<(), ()>(()))
        }), Some(Ok(())));
        let back = action(&shell, HOME).unwrap();
        shell.update(AppEvent::Resized(WindowMetrics::new(1080, 320)));
        assert!(item(&shell, "Couldn’t open document").is_none());
        assert_eq!(action(&shell, HOME), Some(back));
        assert!(item(&shell, "Could not open the PDF.").is_some());
        assert!(!shell.update(AppEvent::Action(back)).is_empty());
        assert!(matches!(shell.route, Route::Home(_)));
    }

    #[test]
    fn recovery_reflows_retain_the_native_tree_and_the_continuing_back_action() {
        use native_ui::dsl::{Content, Node};
        // Retained Android views match by ordered kind and child count, not by ActionId.
        fn shape(n: &Node<'_>, out: &mut Vec<(&'static str, usize)>) {
            let (kind, children): (_, &[Node<'_>]) = match n.content {
                Content::Frame { children } => ("frame", children),
                Content::PassThroughFrame { children } => ("pass", children),
                Content::Button { .. } => ("button", &[]),
                Content::Text { .. } => ("text", &[]),
                #[cfg(feature = "managed-document-editor")]
                Content::AndroidPoliteStatus { .. } => ("polite", &[]),
                _ => panic!("unexpected recovery node"),
            };
            out.push((kind, children.len()));
            for c in children { shape(c, out); }
        }
        let f = OpenFailure::returning_home(UNAVAILABLE);
        let mut original = None;
        let mut back = None;
        let mut withdrawn = None;
        let mut pick = None;
        // Title and both actions -> compact pair -> just Back -> pair -> title.
        for (w, h, choose_visible) in [(420, 840, true), (420, 128, true),
                                       (420, 64, false), (420, 128, true), (420, 840, true)] {
            let mut tree = Vec::new();
            f.with_node(IRect::new(0, 0, w, h), 1.0, 1.0, LeftToRight, |root| {
                shape(root, &mut tree);
                Some(Ok::<(), ()>(()))
            }).unwrap().unwrap();
            assert_eq!(&tree, original.get_or_insert_with(|| tree.clone()), "reflow would replace the focused recovery view");
            let home = f.home_action().unwrap();
            assert_eq!(home, *back.get_or_insert(home));
            assert_eq!(f.offered.get().is_some(), choose_visible);
            if !choose_visible {
                withdrawn = pick.take();
                assert!(!f.chooses(withdrawn.unwrap()));
            }
            if let Some(id) = f.offered.get() {
                assert_ne!(Some(id), withdrawn);
                pick = Some(id);
            }
        }
    }

    #[test]
    fn failure_back_requires_a_current_presentation() {
        let mut shell = Shell::default();
        let roomy = WindowMetrics::new(480, 920);
        shell.update(AppEvent::Opened(roomy));
        shell.route = Route::External(Flow(Err(OpenFailure::returning_home(UNAVAILABLE))));
        let scope = shell.route_back_scope().unwrap();
        let first = action(&shell, HOME).unwrap();
        assert_eq!(action(&shell, HOME), Some(first), "repaint must retain the active button");

        shell.update(AppEvent::Resized(WindowMetrics::new(360, 12)));
        shell.update(AppEvent::Resized(roomy));
        assert!(shell.update(AppEvent::Action(first)).is_empty(), "hidden Back revived before remount");
        let restored = action(&shell, HOME).unwrap();
        assert_ne!(first, restored);
        assert_eq!(shell.present_open_failure(|_| None::<Result<(), ()>>), Some(Ok(())));
        assert!(shell.update(AppEvent::Action(restored)).is_empty(), "skipped mount retained Back");

        let mounted = action(&shell, HOME).unwrap();
        assert_eq!(shell.present_open_failure(|_| Some(Err("bind failed"))), Some(Err("bind failed")));
        assert!(shell.update(AppEvent::Action(mounted)).is_empty(), "failed mount retained Back");
        assert_eq!(shell.route_back_scope(), Some(scope), "visible Back must not replace system Back");
        let current = action(&shell, HOME).unwrap();
        assert_ne!(mounted, current);
        assert!(!shell.update(AppEvent::Action(current)).is_empty());
        assert!(matches!(shell.route, Route::Home(_)));
    }

    #[test]
    fn unsubmitted_or_retired_terminal_choice_never_becomes_accepted() {
        use native_ui::dsl::{Content, Node};
        fn choose(root: &Node<'_>) -> Option<ActionId> {
            visible_leaves(root).into_iter().find_map(|(_, node)| match node.content {
                Content::Button { label: PICK, action, enabled: true, .. } => Some(action),
                _ => None,
            })
        }
        let failure = OpenFailure::new("Missing ZIP end record");
        let roomy = IRect::new(0, 0, 700, 128);
        let tiny = IRect::new(0, 0, 700, 64);
        assert_eq!(failure.preview(roomy, 1.0, 1.0, LeftToRight, choose), None);
        let mut proposed = None;
        assert_eq!(failure.with_node(roomy, 1.0, 1.0, LeftToRight, |root| {
            proposed = choose(root);
            None::<Result<(), ()>>
        }), None);
        let skipped = proposed.take().unwrap();
        assert!(!failure.chooses(skipped));
        assert_eq!(failure.with_node(roomy, 1.0, 1.0, LeftToRight, |root| {
            proposed = choose(root);
            Some(Err("failed bind"))
        }), Some(Err("failed bind")));
        let rejected = proposed.take().unwrap();
        assert_ne!(rejected, skipped);
        assert!(!failure.chooses(rejected));

        let accepted = |proposed: &mut Option<ActionId>| {
            assert_eq!(failure.with_node(roomy, 1.0, 1.0, LeftToRight, |root| {
                *proposed = choose(root);
                assert!(!failure.chooses((*proposed).unwrap())); // not yet acknowledged
                Some(Ok::<(), ()>(()))
            }), Some(Ok(())));
            let id = proposed.take().unwrap();
            assert!(failure.chooses(id));
            id
        };
        let old = accepted(&mut proposed);
        failure.remeasure(tiny, 1.0, 1.0); // no intermediate mount
        failure.remeasure(roomy, 1.0, 1.0);
        assert!(!failure.chooses(old));
        let current = accepted(&mut proposed);
        assert_ne!(old, current);
        assert!(!failure.chooses(skipped) && !failure.chooses(rejected) && !failure.chooses(old));
    }

    #[test]
    fn terminal_choose_id_space_exhausts_without_recycling() {
        let edge = AtomicU32::new(0x01ff_ffff);
        assert_eq!(reserve_choose(&edge), Some(ActionId(0x01ff_ffff)));
        assert_eq!(reserve_choose(&edge), None);
        assert_eq!(reserve_choose(&edge), None);
    }

    #[test]
    fn no_current_service_is_not_a_success_or_a_saved_retry() {
        let mut shell = Shell::default();
        shell.update(AppEvent::Opened(WindowMetrics::new(480, 920)));
        shell.route = Route::External(Flow(Err(OpenFailure::new(UNAVAILABLE))));
        let choose = action(&shell, "Choose another document").unwrap();
        shell.reduce(AppEvent::Action(choose), |expected| { assert!(matches!(expected, crate::OpenRequest::Picker(None))); None });
        assert!(matches!(shell.route, Route::NeedsHost { effect: HomeEffect::OpenPicker, .. }));
        assert!(shell.reduce(AppEvent::Action(choose), |_| panic!("replayed activation")).is_empty());
        shell.update(AppEvent::Action(BACK_TO_HOME));
        assert!(matches!(shell.route, Route::Home(_)));
    }
}
