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
