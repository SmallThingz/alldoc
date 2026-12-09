//! Terminal open failures carry display text and a single route-scoped action, not an openable target.
use native_ui::{IRect, dsl::{ActionId, Node}, ui};
use std::{cell::Cell, sync::atomic::{AtomicU32, Ordering}};

const PICK: &str = "Choose another document";
const HOME: &str = "Back to Home";

#[derive(Debug)]
pub(crate) struct OpenFailure {
    message: &'static str,
    /// The displayed terminal error may leave for Home, never replay the failed open.
    pub(crate) back: Option<std::num::NonZeroU32>,
    /// Only the current successfully presented Choose, not a remembered selection.
    offered: Cell<Option<ActionId>>,
}

#[derive(Clone, Copy)]
struct Layout {
    reason: IRect,
    choose: Option<IRect>,
    home: Option<IRect>,
}

impl Layout {
    fn new(bounds: IRect, density: f32, font_scale: f32, choose: bool) -> Self {
        let scale = |s: f32| if s > 0.0 && s.is_finite() { f64::from(s) } else { 1.0 };
        let (d, font) = (scale(density), scale(font_scale).max(1.0));
        let px = |dp: f64| (dp * d).ceil().clamp(1.0, f64::from(i32::MAX)) as i64;
        let (w, h) = (i64::from(bounds.right).max(0), i64::from(bounds.bottom).max(0));
        let rect = |l, t, r, b| IRect::new(l as i32, t as i32, r as i32, b as i32);
        let gap = px(8.0);
        let touch = px(48.0);
        let button = touch.max(px(24.0 * font + 16.0));
        let line = px(24.0 * font);
        let reason_cap = px(80.0 * font);
        // Responsive room budgets, not intrinsic widths for any particular
        // label. The stock host still owns padding, shaping, wrap and clipping.
        let pick_width = 5 * button;
        let back_width = 3 * button;

        if choose && w >= pick_width && h >= line + 2 * (gap + button) {
            let row = (h / 3).min(px(80.0)).min((h - line - 2 * gap) / 2).max(button);
            let end = (h - 2 * (gap + row)).min(reason_cap);
            let first = end + gap;
            let second = first + row + gap;
            return Self { reason: rect(0, 0, w, end), choose: Some(rect(0, first, w, first + row)),
                home: Some(rect(0, second, w, second + row)) };
        }
        if choose && w >= pick_width + gap + back_width && h >= line + gap + button {
            let end = (h - gap - button).min(reason_cap);
            let y = end + gap;
            let split = ((w - gap) / 2).clamp(pick_width, w - gap - back_width);
            return Self { reason: rect(0, 0, w, end), choose: Some(rect(0, y, split, y + button)),
                home: Some(rect(split + gap, y, w, y + button)) };
        }
        // Back is the escape, not a second long-label admission test. Prefer
        // a full-width target when height permits; on a short wide pane put
        // it beside the reason. Below 48dp, a visible Back is best effort,
        // never certified touch or glyph fit; Choose is not armed here.
        let visible = px(24.0);
        if w >= visible && h >= line + gap + button {
            let row = (h / 2).min(px(80.0)).min(h - line - gap).max(button);
            let end = (h - gap - row).min(reason_cap);
            return Self { reason: rect(0, 0, w, end), choose: None,
                home: Some(rect(0, end + gap, w, end + gap + row)) };
        }
        let horizontal = w >= 2 * visible + gap && h >= visible;
        let horizontal_target = w >= touch + visible + gap && h >= touch;
        let vertical_target = w >= touch && h >= touch + visible;
        if horizontal && (horizontal_target || !vertical_target) {
            let reason_width = if w >= 2 * touch + gap { touch } else { visible };
            let home_width = back_width.min(w - gap - reason_width);
            let left = w - home_width;
            return Self { reason: rect(0, 0, left - gap, h), choose: None,
                home: Some(rect(left, 0, w, h)) };
        }
        if w >= visible && h >= 2 * visible {
            let row = if h >= visible + touch { (h - visible).min(button) } else { h / 2 };
            return Self { reason: rect(0, 0, w, h - row), choose: None,
                home: Some(rect(0, h - row, w, h)) };
        }
        // Keep the exact reason even if the view cannot fit it; there's no
        // room for an on-screen escape; system Back does not require a button slot.
        Self { reason: rect(0, 0, w, h), choose: None, home: None }
    }
}

fn reserve_choose(next: &AtomicU32) -> Option<ActionId> {
    next.fetch_update(Ordering::Relaxed, Ordering::Relaxed, |id|
        (id < 0x0200_0000).then(|| id + 1)).ok().map(ActionId)
}

impl OpenFailure {
    pub(super) fn new(message: &'static str) -> Self {
        Self { message, back: None, offered: Cell::new(None) }
    }

    pub(super) fn returning_home(message: &'static str) -> Self {
        Self { back: crate::platform_contract::new_back_owner(), ..Self::new(message) }
    }

    pub(super) fn message(&self) -> &'static str { self.message }
    pub(crate) fn chooses(&self, action: ActionId) -> bool { self.offered.get() == Some(action) }

    pub(crate) fn remeasure(&self, bounds: IRect, density: f32, font: f32) {
        // Withdraw before the next frame, including a shrink/grow with no
        // intermediate successful presentation. Continuing offers keep their ID.
        if self.offered.get().is_some() && Layout::new(bounds, density, font, true).choose.is_none() {
            self.offered.set(None);
        }
    }

    pub(crate) fn with_node<E>(&self, bounds: IRect, density: f32, font: f32, back: ActionId,
        submit: impl FnOnce(&Node<'_>) -> Option<Result<(), E>>,
    ) -> Option<Result<(), E>> {
        // Separate from Home's selections and the PDF-page Retry range.
        // An omitted/failed/skipped offer cannot be revived by a later render.
        static NEXT: AtomicU32 = AtomicU32::new(0x0100_0000);
        let previous = self.offered.take();
        let mut layout = Layout::new(bounds, density, font, true);
        let offer = layout.choose.and_then(|_| previous.or_else(|| reserve_choose(&NEXT)));
        if layout.choose.is_some() && offer.is_none() {
            layout = Layout::new(bounds, density, font, false);
        }
        let result = self.scene(bounds, layout, offer, back, submit);
        if matches!(result, Some(Ok(()))) { self.offered.set(offer); }
        result
    }

    /// A read-only projection cannot mint, confirm or withdraw an action.
    pub(crate) fn preview<R>(&self, bounds: IRect, density: f32, font: f32, back: ActionId,
        submit: impl FnOnce(&Node<'_>) -> R,
    ) -> R {
        let offer = self.offered.get();
        self.scene(bounds, Layout::new(bounds, density, font, offer.is_some()), offer, back, submit)
    }

    fn scene<R>(&self, bounds: IRect, layout: Layout, offer: Option<ActionId>, back: ActionId,
        submit: impl FnOnce(&Node<'_>) -> R,
    ) -> R {
        let reason = ui!(text(layout.reason, None, self.message));
        let home = layout.home.map(|slot| ui!(button(slot, None, HOME, back, true)));
        let pick = layout.choose.zip(offer)
            .map(|(slot, action)| ui!(button(slot, None, PICK, action, true)));
        match (pick, home) {
            (Some(pick), Some(home)) => submit(&ui!(frame(bounds, None, &[reason, pick, home]))),
            (_, Some(home)) => submit(&ui!(frame(bounds, None, &[reason, home]))),
            _ => submit(&ui!(frame(bounds, None, &[reason]))),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::super::*;
    use super::{HOME, PICK, reserve_choose};
    use crate::{BACK_TO_HOME, Home, HomeEffect, Route, Shell};
    use native_ui::{IRect, app::{AppEvent, WindowMetrics}, dsl::ActionId};
    use smallthingz_native_ui::alldoc::ReaderPalette;
    use std::{fs::File, io::Write, os::fd::OwnedFd, sync::atomic::AtomicU32};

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
        assert_eq!(item(&shell, "Missing ZIP end record"), Some(None));
        assert!(shell.route_back_scope().is_some(), "a failed internal parse must return to Home");
        assert_eq!(action(&shell, "Back to Home"), Some(BACK_TO_HOME));
        assert!(shell.reduce(AppEvent::Action(loading_back), |_| panic!("opened picker")).is_empty(),
            "queued loading Back dismissed the failure");
        let old = action(&shell, CHOOSE).unwrap();

        // An inline launch failure must not make an already queued tap current again.
        shell.reduce(AppEvent::Action(old), |expected| {
            assert!(matches!(expected, crate::OpenRequest::Picker(None)));
            Some(Route::External(Flow(Err(OpenFailure::new(UNAVAILABLE)))))
        });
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
            assert_eq!(failure.with_node(bounds, density, font, BACK_TO_HOME, |root| {
                let Content::Frame { children } = &root.content else { panic!("failure root"); };
                assert!(matches!(children[0].content, Content::Text { text } if text == reason));
                for (i, a) in children.iter().enumerate() {
                    let r = a.bounds;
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
                    assert!(children[..i].iter().all(|b| r.right <= b.bounds.left || b.bounds.right <= r.left
                        || r.bottom <= b.bounds.top || b.bounds.bottom <= r.top));
                }
                match shape {
                    "pair" | "unequal" | "stack" => {
                        assert_eq!(children.len(), 3);
                        assert_eq!(active(&children[1]), Some(PICK));
                        assert_eq!(active(&children[2]), Some(HOME));
                        assert_eq!(children[1].bounds.top == children[2].bounds.top, shape != "stack");
                        if shape == "unequal" {
                            assert_eq!((children[1].bounds.right, children[2].bounds.left), (240, 248));
                        }
                        if shape == "stack" {
                            for n in children.iter() { assert_eq!((n.bounds.left, n.bounds.right), (0, w)); }
                        }
                        let Content::Button { action, .. } = children[1].content else { panic!("choose"); };
                        if let Some(last) = last { assert_eq!(action, last); }
                        last = Some(action);
                    }
                    "back" | "best" => {
                        assert_eq!(children.len(), 2);
                        assert_eq!(active(&children[1]), Some(HOME));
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

    #[test]
    fn unsubmitted_or_retired_terminal_choice_never_becomes_accepted() {
        use native_ui::dsl::{Content, Node};
        fn choose(root: &Node<'_>) -> Option<ActionId> {
            let Content::Frame { children } = &root.content else { return None; };
            children.iter().find_map(|node| match node.content {
                Content::Button { label: PICK, action, enabled: true, .. } => Some(action),
                _ => None,
            })
        }
        let failure = OpenFailure::new("Missing ZIP end record");
        let roomy = IRect::new(0, 0, 700, 128);
        let tiny = IRect::new(0, 0, 700, 64);
        assert_eq!(failure.preview(roomy, 1.0, 1.0, BACK_TO_HOME, choose), None);
        let mut proposed = None;
        assert_eq!(failure.with_node(roomy, 1.0, 1.0, BACK_TO_HOME, |root| {
            proposed = choose(root);
            None::<Result<(), ()>>
        }), None);
        let skipped = proposed.take().unwrap();
        assert!(!failure.chooses(skipped));
        assert_eq!(failure.with_node(roomy, 1.0, 1.0, BACK_TO_HOME, |root| {
            proposed = choose(root);
            Some(Err("failed bind"))
        }), Some(Err("failed bind")));
        let rejected = proposed.take().unwrap();
        assert_ne!(rejected, skipped);
        assert!(!failure.chooses(rejected));

        let accepted = |proposed: &mut Option<ActionId>| {
            assert_eq!(failure.with_node(roomy, 1.0, 1.0, BACK_TO_HOME, |root| {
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
