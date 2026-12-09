//! Real importer, retained Reader, error route and Home admission; no mock parser.
#![cfg(all(feature = "terminal", target_os = "linux"))]
use alldoc_app::terminal_app::TerminalApp;
use native_ui::{RenderTarget, app::{AppEvent, WindowMetrics}, dsl::{ActionId, Content, Node}, terminal::{TerminalMetrics, TerminalSurface, TerminalTheme}};
use std::{path::{Path, PathBuf}, sync::atomic::{AtomicU32, Ordering}};
fn path(name: &str) -> PathBuf { Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures").join(name) }
fn size(rows: u16) -> WindowMetrics { WindowMetrics::new(480, u32::from(rows) * 16) }
fn button(n: &Node<'_>, label: &str) -> Option<ActionId> {
    match n.content {
        Content::Button { label: actual, action, enabled: true, .. } if actual == label => Some(action),
        Content::Frame { children } => children.iter().find_map(|n| button(n, label)),
        _ => None,
    }
}
fn action(app: &TerminalApp, label: &str) -> ActionId { app.with_node(|n| button(n, label)).flatten().expect(label) }
fn press(app: &mut TerminalApp, label: &str) -> ActionId {
    let a = action(app, label); assert!(!app.update(AppEvent::Action(a)).is_empty()); a
}
fn paint(app: &TerminalApp) -> Vec<String> {
    let mut s = TerminalSurface::new(60, 22, TerminalMetrics::default(), TerminalTheme::default()).unwrap();
    app.with_node(|n| s.render(n).unwrap()).unwrap(); s.present(&mut std::io::sink()).unwrap();
    (0..22).map(|row| { let mut text = String::new(); assert!(s.row_text(row, &mut text)); text }).collect()
}
struct Invalid(PathBuf);
impl Invalid {
    fn new() -> Self {
        static NEXT: AtomicU32 = AtomicU32::new(0);
        let path = std::env::temp_dir().join(format!("alldoc-recovery-{}-{}.docx", std::process::id(), NEXT.fetch_add(1, Ordering::Relaxed)));
        use std::io::Write;
        let mut file = std::fs::OpenOptions::new().write(true).create_new(true).open(&path).unwrap();
        file.write_all(&include_bytes!("fixtures/report.docx")[..64]).unwrap();
        Self(path)
    }
}
impl Drop for Invalid { fn drop(&mut self) { std::fs::remove_file(&self.0).unwrap(); } }
#[test]
fn missing_then_invalid_open_restore_same_reader_and_reject_retired_errors() {
    let invalid = Invalid::new(); let missing = path("absent-recovery.docx"); assert!(!missing.exists());
    let mut app = TerminalApp::open_locals(vec![path("report.docx"), missing, invalid.0.clone(), path("table.rtf")]).unwrap();
    app.update(AppEvent::Opened(size(22)));
    // Reach a nonzero source-byte page inside an authored DOCX paragraph.
    for n in 0..12 { if paint(&app).join("\n").contains("continued") { break; } assert!(n < 11); press(&mut app, "Next text"); }
    let anchored = paint(&app);
    assert!(anchored.join("\n").contains("Selected document (DOCX)"));
    assert!(anchored.join("\n").contains("continued"));
    let mut stale_back = None;
    for expected in ["Document not found.", "Invalid or unsupported document."] {
        let previous = action(&app, "Previous text");
        press(&mut app, "Back to Home");
        if app.with_node(|n| button(n, "Library")).flatten().is_some() { press(&mut app, "Library"); }
        assert!(app.with_node(|n| button(n, "Library (selected)")).flatten().is_some());
        let home_open = press(&mut app, "Open a document");
        let failed = paint(&app); assert!(failed.join("\n").contains(expected));
        assert!(!failed.join("\n").contains("Selected document"));
        for retired in [Some(previous), Some(home_open), stale_back].into_iter().flatten() {
            assert!(app.update(AppEvent::Action(retired)).is_empty()); assert_eq!(paint(&app), failed);
        }
        // A lifecycle redraw cannot consume another candidate or discard the failure.
        app.update(AppEvent::Opened(size(22))); assert_eq!(paint(&app), failed);
        app.update(AppEvent::Resized(size(24))); app.update(AppEvent::Resized(size(22)));
        assert_eq!(paint(&app), failed);
        let back = press(&mut app, "Back to document");
        assert_eq!(paint(&app), anchored, "selected format, block or scroll anchor changed");
        assert!(app.update(AppEvent::Action(back)).is_empty()); assert_eq!(paint(&app), anchored);
        assert!(app.update(AppEvent::Action(previous)).is_empty(),
            "the prior presentation must not page the restored document");
        assert_eq!(paint(&app), anchored);
        stale_back = Some(back);
    }
    // Reader paging remains live after both failures, not a frozen screenshot.
    press(&mut app, "Previous text"); assert_ne!(paint(&app), anchored);
    press(&mut app, "Next text"); assert_eq!(paint(&app), anchored);
    press(&mut app, "Back to Home");
    assert!(app.with_node(|n| button(n, "Library (selected)")).flatten().is_some());
    press(&mut app, "Open a document");
    let replacement = paint(&app); assert!(replacement.join("\n").contains("Selected document (RTF)"));
    assert!(!replacement.join("\n").contains("continued"));
    assert!(app.update(AppEvent::Action(stale_back.unwrap())).is_empty()); assert_eq!(paint(&app), replacement);
    app.update(AppEvent::Closed); assert!(app.with_node(|_| ()).is_none());
}
#[test]
fn close_from_error_discards_retained_reader_and_initial_failure_enters_no_terminal() {
    let invalid = Invalid::new(); let missing = path("absent-recovery.docx");
    assert!(TerminalApp::open_local(missing.clone()).is_err());
    assert!(TerminalApp::open_local(invalid.0.clone()).is_err());
    let mut app = TerminalApp::open_locals(vec![path("table.rtf"), missing, path("report.docx")]).unwrap();
    app.update(AppEvent::Opened(size(22))); press(&mut app, "Back to Home"); press(&mut app, "Open a document");
    let old_back = action(&app, "Back to document");
    app.update(AppEvent::Closed); assert!(app.with_node(|_| ()).is_none());
    app.update(AppEvent::Opened(size(22)));
    assert!(app.update(AppEvent::Action(old_back)).is_empty());
    assert!(app.with_node(|n| button(n, "Open a document")).flatten().is_none());
    let home = paint(&app).join("\n"); assert!(!home.contains("Document not found") && !home.contains("Selected document"));
    app.update(AppEvent::Closed);
}
