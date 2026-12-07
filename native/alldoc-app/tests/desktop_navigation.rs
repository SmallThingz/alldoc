//! Shared production state, real DOCX importer; not a rendered Qt test.
#![cfg(all(feature = "desktop-qt", target_os = "linux"))]
use alldoc_app::desktop_app::DesktopApp;
use native_ui::{app::{AppEvent, WindowMetrics}, dsl::{ActionId, Content, Node}};
use std::path::Path;
fn visit(n: &Node<'_>, out: &mut Vec<(String, Option<ActionId>)>) {
    match n.content {
        Content::Text { text } => out.push((text.to_owned(), None)),
        Content::Button { label, action, enabled: true, .. } => out.push((label.to_owned(), Some(action))),
        Content::Frame { children } | Content::PassThroughFrame { children } => for n in children { visit(n, out); },
        _ => {}
    }
}
fn rows(a: &DesktopApp) -> Vec<(String, Option<ActionId>)> {
    let mut out=vec![]; a.with_node(|n| visit(n,&mut out)); out
}
fn action(a: &DesktopApp, text: &str) -> ActionId {
    rows(a).into_iter().find(|(s,id)| s.contains(text) && id.is_some()).unwrap_or_else(|| panic!("missing {text}: {:?}",rows(a))).1.unwrap()
}
fn text(a: &DesktopApp) -> String { rows(a).into_iter().map(|(s,_)|s).collect::<Vec<_>>().join("\n") }
#[test]
fn local_library_reader_roundtrip_retains_cursor_at_two_widths() {
    let fixture=Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/report.docx");
    let mut app=DesktopApp::open_local(fixture).unwrap();
    app.update(AppEvent::Opened(WindowMetrics::new(900,700)));
    for width in [900,520] {
        app.update(AppEvent::Resized(WindowMetrics::new(width,700)));
        assert!(text(&app).contains("report.docx"));
        let entry=action(&app,"report.docx"); app.update(AppEvent::Action(entry));
        assert!(text(&app).contains("Selected document (DOCX)"));
        let next=action(&app,"Next text"); app.update(AppEvent::Action(next));
        let retained=text(&app);
        let back=action(&app,"Back to Home"); app.update(AppEvent::Action(back));
        assert!(text(&app).contains("report.docx"));
        // A retired Library row cannot reopen the retained Reader.
        app.update(AppEvent::Action(entry)); assert!(text(&app).contains("report.docx"));
        let entry=action(&app,"report.docx"); app.update(AppEvent::Action(entry));
        assert_eq!(text(&app),retained);
        let back=action(&app,"Back to Home"); app.update(AppEvent::Action(back));
    }
    let old=action(&app,"report.docx"); app.update(AppEvent::Closed);
    app.update(AppEvent::Opened(WindowMetrics::new(900,700)));
    app.update(AppEvent::Action(old)); assert!(app.with_node(|_|()).is_none());
}
#[test]
fn invalid_local_file_never_enters_the_gui() {
    assert!(DesktopApp::open_local(Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/absent-gui.docx")).is_err());
}

fn fixture(name: &str) -> std::path::PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures").join(name)
}
fn press(app: &mut DesktopApp, label: &str) -> ActionId {
    let id = action(app, label);
    assert!(!app.update(AppEvent::Action(id)).is_empty());
    id
}
struct LocalFiles(std::path::PathBuf);
impl LocalFiles {
    fn new() -> Self {
        use std::sync::atomic::{AtomicU32, Ordering};
        static NEXT: AtomicU32 = AtomicU32::new(0);
        let dir = std::env::temp_dir().join(format!("alldoc-desktop-batch-{}-{}",
            std::process::id(), NEXT.fetch_add(1, Ordering::Relaxed)));
        std::fs::create_dir(&dir).unwrap();
        Self(dir)
    }
    fn malformed(&self) -> std::path::PathBuf {
        let path = self.0.join("malformed.docx");
        std::fs::write(&path, &include_bytes!("fixtures/report.docx")[..64]).unwrap();
        path
    }
}
impl Drop for LocalFiles { fn drop(&mut self) { std::fs::remove_dir_all(&self.0).unwrap(); } }

#[test]
fn two_fixture_entries_retain_their_own_readers_and_later_errors_restore_the_last_one() {
    let files = LocalFiles::new();
    let malformed = files.malformed();
    let missing = files.0.join("missing.rtf");
    let mut app = DesktopApp::open_locals(vec![fixture("report.docx"), fixture("table.rtf"), malformed, missing]).unwrap();
    app.update(AppEvent::Opened(WindowMetrics::new(900,700)));
    assert!(!text(&app).contains("Invalid or unsupported")); // no eager failure UI
    press(&mut app,"report.docx");
    press(&mut app,"Next text"); press(&mut app,"Next text");
    let docx = text(&app);
    assert!(docx.contains("Selected document (DOCX)"));
    assert!(docx.contains("Block 3"));
    press(&mut app,"Back to Home");
    press(&mut app,"table.rtf");
    let rtf = text(&app);
    assert!(rtf.contains("Selected document (RTF)"));
    assert!(rtf.contains("Name") && rtf.contains("Value"));
    let hidden_back = press(&mut app,"Back to Home");
    let retired_row = press(&mut app,"malformed.docx");
    assert!(text(&app).contains("Invalid or unsupported document."));
    let failure = text(&app);
    assert!(app.update(AppEvent::Action(hidden_back)).is_empty());
    assert!(app.update(AppEvent::Action(retired_row)).is_empty());
    assert_eq!(text(&app),failure);
    let first_failure_back = press(&mut app,"Back to document");
    assert!((0x8000_0000..0x8100_0000).contains(&first_failure_back.0));
    assert_eq!(text(&app),rtf); // B, not the older A
    press(&mut app,"Back to Home");
    assert!(!text(&app).contains("malformed.docx")); // consumed, never reopened
    assert!(app.update(AppEvent::Action(retired_row)).is_empty());
    press(&mut app,"report.docx"); assert_eq!(text(&app),docx);
    press(&mut app,"Back to Home");
    press(&mut app,"missing.rtf");
    assert!(text(&app).contains("Document not found."));
    let second_failure = text(&app);
    assert!(app.update(AppEvent::Action(first_failure_back)).is_empty());
    assert_eq!(text(&app),second_failure);
    press(&mut app,"Back to document"); assert_eq!(text(&app),docx); // now A is the latest
    press(&mut app,"Back to Home");
    assert!(!text(&app).contains("missing.rtf"));
    press(&mut app,"table.rtf"); assert_eq!(text(&app),rtf);
    app.update(AppEvent::Closed);
    app.update(AppEvent::Action(first_failure_back));
    app.update(AppEvent::Opened(WindowMetrics::new(900,700)));
    assert!(app.with_node(|_|()).is_none());
}

#[test]
fn same_title_entries_are_not_deduplicated_or_keyed_by_the_label() {
    let files = LocalFiles::new();
    let mut paths = vec![];
    for (dir, source) in [("left","table.rtf"),("right","codepage.rtf")] {
        let dir = files.0.join(dir); std::fs::create_dir(&dir).unwrap();
        let path = dir.join("same.rtf");
        std::fs::copy(fixture(source), &path).unwrap(); paths.push(path);
    }
    let mut app = DesktopApp::open_locals(paths).unwrap();
    app.update(AppEvent::Opened(WindowMetrics::new(900,700)));
    let entries = |app: &DesktopApp| rows(app).into_iter()
        .filter_map(|(label,id)| label.starts_with("same.rtf").then_some(id).flatten()).collect::<Vec<_>>();
    let first = entries(&app); assert_eq!(first.len(),2); assert_ne!(first[0],first[1]);
    app.update(AppEvent::Action(first[0])); let left = text(&app);
    assert!(left.contains("Name") || left.contains("Bell")); press(&mut app,"Back to Home");
    let second = entries(&app); assert_eq!(second.len(),2);
    app.update(AppEvent::Action(second[1])); let right = text(&app);
    // Home sorts equal-title rows by its own stable policy, not CLI position.
    assert!(right.contains("Name") || right.contains("Bell"));
    assert_ne!(left.contains("Name"),right.contains("Name"));
    assert_ne!(left.contains("Bell"),right.contains("Bell"));
    assert_ne!(left,right);
    press(&mut app,"Back to Home");
    let again = entries(&app); app.update(AppEvent::Action(again[0])); assert_eq!(text(&app),left);
}

#[test]
fn failure_before_any_reader_returns_to_library_and_cannot_survive_close() {
    let files = LocalFiles::new(); let bad = files.malformed();
    let mut app = DesktopApp::open_locals(vec![fixture("report.docx"),bad]).unwrap();
    app.update(AppEvent::Opened(WindowMetrics::new(900,700)));
    press(&mut app,"malformed.docx");
    let back = action(&app,"Back to Home");
    let failure = text(&app);
    app.update(AppEvent::Resized(WindowMetrics::new(520,700)));
    assert_eq!(text(&app),failure);
    press(&mut app,"Back to Home");
    assert!(text(&app).contains("report.docx") && !text(&app).contains("malformed.docx"));
    press(&mut app,"report.docx"); assert!(text(&app).contains("Block 1"));
    app.update(AppEvent::Action(back)); assert!(text(&app).contains("Block 1"));
    app.update(AppEvent::Closed); app.update(AppEvent::Action(back));
    assert!(app.with_node(|_|()).is_none());
    // Closing the failure itself drops both pending entries and the return ticket.
    let mut app = DesktopApp::open_locals(vec![fixture("report.docx"), files.malformed()]).unwrap();
    app.update(AppEvent::Opened(WindowMetrics::new(900,700)));
    press(&mut app,"malformed.docx"); let back = action(&app,"Back to Home");
    app.update(AppEvent::Closed); app.update(AppEvent::Opened(WindowMetrics::new(900,700)));
    app.update(AppEvent::Action(back)); assert!(app.with_node(|_|()).is_none());
}

#[test]
fn initial_failure_and_input_cap_refuse_before_admitting_a_batch() {
    use alldoc_app::document::OpenError;
    let files = LocalFiles::new();
    assert!(matches!(DesktopApp::open_locals(vec![files.malformed(),fixture("report.docx")]),Err(OpenError::Parse(_))));
    let absent = files.0.join("not-present.docx");
    for paths in [vec![],vec![absent;5]] {
        assert!(matches!(DesktopApp::open_locals(paths),Err(OpenError::Io(e)) if e.kind()==std::io::ErrorKind::InvalidInput));
    }
}
