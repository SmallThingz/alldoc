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
        assert!(rows(&app).iter().any(|(s,id)| id.is_none() && s == "Selected document (DOCX)\nText preview; not original layout."));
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
        .filter_map(|(label,id)| label.contains("same.rtf").then_some(id).flatten()).collect::<Vec<_>>();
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

#[test]
fn mounted_local_reader_rejects_other_and_previous_mount_controls() {
    let files = LocalFiles::new();
    let mut paths = vec![];
    for name in ["first.docx", "second.docx"] {
        let path = files.0.join(name);
        std::fs::copy(fixture("report.docx"), &path).unwrap(); paths.push(path);
    }
    let mut app = DesktopApp::open_locals(paths).unwrap();
    app.update(AppEvent::Opened(WindowMetrics::new(900,700)));
    press(&mut app,"first.docx");
    let old_next = press(&mut app,"Next text");
    let old_previous = action(&app,"Previous text");
    let first = text(&app);
    let old_back = press(&mut app,"Back to Home");
    press(&mut app,"second.docx");
    let second = text(&app);
    for stale in [old_next, old_previous, old_back, ActionId(0x2500), ActionId(0x2501), ActionId(0xff00_0001)] {
        assert!(app.update(AppEvent::Action(stale)).is_empty(), "foreign Reader control was accepted");
        assert_eq!(text(&app), second);
    }
    press(&mut app,"Next text"); assert_ne!(text(&app),second);
    let second_back = press(&mut app,"Back to Home");
    press(&mut app,"first.docx"); assert_eq!(text(&app),first);
    for stale in [old_next, old_previous, old_back, second_back] {
        assert!(app.update(AppEvent::Action(stale)).is_empty(), "retired mount control was accepted");
        assert_eq!(text(&app),first);
    }
    // Resize is the same mount, not a source of fresh authority.
    let current = action(&app,"Next text");
    app.update(AppEvent::Resized(WindowMetrics::new(520,700)));
    assert_eq!(action(&app,"Next text"),current);
    assert!(!app.update(AppEvent::Action(current)).is_empty());
    app.update(AppEvent::Closed);
    assert!(app.update(AppEvent::Action(current)).is_empty());
    assert!(app.with_node(|_|()).is_none());
}

#[test]
fn multi_document_names_and_error_return_keep_the_original_slot_identity() {
    let files = LocalFiles::new();
    let mut same = vec![];
    for (dir, source) in [("left","table.rtf"),("right","codepage.rtf")] {
        let dir = files.0.join(dir); std::fs::create_dir(&dir).unwrap();
        let path = dir.join("same.rtf"); std::fs::copy(fixture(source),&path).unwrap(); same.push(path);
    }
    let mut app = DesktopApp::open_locals(vec![same.remove(0),files.malformed(),same.remove(0)]).unwrap();
    app.update(AppEvent::Opened(WindowMetrics::new(900,700)));
    let names: Vec<_> = rows(&app).into_iter().filter(|(s,id)| id.is_some() && s.contains("same.rtf")).collect();
    assert_eq!(names.len(),2);
    assert_ne!(names[0].0,names[1].0,"distinct documents have identical declared accessible names");
    press(&mut app,"Document 3: same.rtf");
    let third = text(&app);
    assert!(third.contains("Document 3: same.rtf · Selected document (RTF)"));
    let scope = rows(&app).into_iter().find(|(s,id)| id.is_none() && s.starts_with("Document 3: same.rtf")).unwrap().0;
    assert_eq!(scope.lines().count(),2); // unchanged shared heading/body geometry
    assert!(third.contains("Bell"));
    let before_failure_back = press(&mut app,"Back to Home");
    press(&mut app,"Document 2: malformed.docx");
    assert!(text(&app).contains("Document 2: malformed.docx: Invalid or unsupported document."));
    let destination = action(&app,"Back to document: Document 3: same.rtf");
    app.update(AppEvent::Action(destination)); assert_eq!(text(&app),third);
    assert!(app.update(AppEvent::Action(before_failure_back)).is_empty());
    assert_eq!(text(&app),third);
    press(&mut app,"Back to Home");
    assert!(!text(&app).contains("Document 2:"));
    assert!(text(&app).contains("Document 3: same.rtf")); // never renumber after failure
    press(&mut app,"Document 1: same.rtf");
    let first = text(&app);
    assert!(first.contains("Document 1: same.rtf · Selected document (RTF)"));
    assert!(first.contains("Name") && first.contains("Value"));
    assert!(!first.contains(files.0.to_str().unwrap())); // no parent path disclosure
}

#[test]
fn display_identity_does_not_replace_filename_sorting() {
    let files = LocalFiles::new();
    let mut paths = vec![];
    for (name, source) in [("z.rtf","table.rtf"),("a.rtf","codepage.rtf")] {
        let path = files.0.join(name); std::fs::copy(fixture(source),&path).unwrap(); paths.push(path);
    }
    let mut app = DesktopApp::open_locals(paths).unwrap();
    app.update(AppEvent::Opened(WindowMetrics::new(900,900)));
    let names = |app: &DesktopApp| rows(app).into_iter()
        .filter_map(|(label,id)| (id.is_some() && label.starts_with("Document ")).then_some(label)).collect::<Vec<_>>();
    press(&mut app,"Sort documents"); press(&mut app,"Name A–Z");
    assert_eq!(names(&app),["Document 2: a.rtf · Documents", "Document 1: z.rtf · Documents"]);
    press(&mut app,"Document 2: a.rtf"); assert!(text(&app).contains("Bell")); press(&mut app,"Back to Home");
    press(&mut app,"Sort documents"); press(&mut app,"Name Z–A");
    assert_eq!(names(&app),["Document 1: z.rtf · Documents", "Document 2: a.rtf · Documents"]);
    press(&mut app,"Document 1: z.rtf"); assert!(text(&app).contains("Name"));
}

#[test]
fn local_display_identity_cannot_add_scope_lines_from_a_filename() {
    let files = LocalFiles::new();
    let path = files.0.join("split\n\r\t\u{2028}\u{2029}name.rtf");
    std::fs::copy(fixture("table.rtf"),&path).unwrap();
    let mut app = DesktopApp::open_locals(vec![fixture("report.docx"),path]).unwrap();
    app.update(AppEvent::Opened(WindowMetrics::new(900,700)));
    press(&mut app,"Document 2: split     name.rtf");
    let scope = rows(&app).into_iter().find(|(s,id)| id.is_none() && s.starts_with("Document 2:")).unwrap().0;
    assert_eq!(scope,"Document 2: split     name.rtf · Selected document (RTF)\nText preview; not original layout.");
    assert_eq!(scope.lines().count(),2);
    assert!(text(&app).contains("Name") && text(&app).contains("Value"));
    press(&mut app,"Back to Home");
    press(&mut app,"Document 2: split     name.rtf");
    assert!(text(&app).contains(&scope));
}


fn editor(app: &DesktopApp) -> Option<(ActionId, String)> {
    fn find(n: &Node<'_>) -> Option<(ActionId, String)> {
        match n.content {
            Content::TextField { field } => Some((field.action, field.field.value.to_owned())),
            Content::Frame { children } | Content::PassThroughFrame { children } => children.iter().find_map(find),
            _ => None,
        }
    }
    app.with_editable_node(find).flatten()
}

#[test]
fn desktop_settled_search_uses_the_real_home_scope_and_retains_reader_identity() {
    use native_ui::dsl::TextFieldChange;
    let mut app = DesktopApp::open_locals(vec![fixture("report.docx"), fixture("table.rtf")]).unwrap();
    app.update(AppEvent::Opened(WindowMetrics::new(900, 700)));
    let (field, value) = editor(&app).unwrap(); assert!(value.is_empty());
    let original_visit = app.editor_visit().unwrap();
    assert!(!app.committed(TextFieldChange { action: field, value: "report" }).is_empty());
    assert_eq!(editor(&app), Some((field, "report".into())));
    assert!(text(&app).contains("report.docx") && !text(&app).contains("table.rtf"));
    app.update(AppEvent::Resized(WindowMetrics::new(520,700)));
    assert_eq!(editor(&app), Some((field, "report".into())));
    assert!(!app.committed(TextFieldChange { action: field, value: "report\n" }).is_empty());
    assert_eq!(editor(&app), Some((field, "report".into()))); // canonical repaint, not new editor
    assert_eq!(app.editor_visit(), Some(original_visit));
    press(&mut app, "report.docx"); press(&mut app, "Next text");
    let prior = text(&app);
    assert!(editor(&app).is_none());
    assert!(app.editor_visit().is_none());
    assert!(app.committed(TextFieldChange { action: field, value: "table" }).is_empty());
    assert_eq!(text(&app), prior);
    press(&mut app, "Back to Home");
    assert_eq!(editor(&app), Some((field, "report".into())));
    assert_ne!(app.editor_visit(), Some(original_visit)); // Same action, genuinely new mount.
    press(&mut app, "report.docx"); assert_eq!(text(&app), prior);
    press(&mut app, "Back to Home"); press(&mut app, "Recents"); press(&mut app, "Library");
    let (replacement, _) = editor(&app).unwrap(); assert_ne!(replacement,field);
    assert!(app.committed(TextFieldChange { action: field, value: "stale" }).is_empty());
    assert!(!app.committed(TextFieldChange { action: replacement, value: "table" }).is_empty());
    assert!(text(&app).contains("table.rtf") && !text(&app).contains("report.docx"));
    app.update(AppEvent::Closed);
    assert!(app.committed(TextFieldChange { action: replacement, value: "late" }).is_empty());
    assert!(editor(&app).is_none());
}

#[test]
fn library_type_changes_keep_the_filter_open_and_apply_to_decoded_documents() {
    let book = Path::new(env!("CARGO_MANIFEST_DIR")).join("../documents/fixtures/fb2-visible-source.fb2");
    let mut app = DesktopApp::open_locals(vec![fixture("report.docx"), book]).unwrap();
    app.update(AppEvent::Opened(WindowMetrics::new(900, 700)));
    let report = "Document 1: report.docx · Documents";
    let book = "Document 2: fb2-visible-source.fb2 · Books";
    assert!(text(&app).contains(report) && text(&app).contains(book));

    let (field, _) = editor(&app).unwrap();
    assert!(!app.committed(native_ui::dsl::TextFieldChange { action: field, value: "report" }).is_empty());
    press(&mut app, "Filter documents");
    let retired = press(&mut app, "Hide Books");
    assert!(app.update(AppEvent::Action(retired)).is_empty());
    assert!(rows(&app).iter().any(|(label, id)| label == "Show Books" && id.is_some()));
    press(&mut app, "Done with filters · 3/4");
    assert!(text(&app).contains("Filter documents · 3/4"));
    assert!(text(&app).contains(report) && !text(&app).contains("fb2-visible-source.fb2"));
    assert_eq!(editor(&app), Some((field, "report".into())));
    assert!(!app.committed(native_ui::dsl::TextFieldChange { action: field, value: "" }).is_empty());
    assert!(text(&app).contains(report) && !text(&app).contains("fb2-visible-source.fb2"));
    press(&mut app, report);
    press(&mut app, "Back to Home");
    assert!(text(&app).contains(report) && !text(&app).contains("fb2-visible-source.fb2"));

    press(&mut app, "Filter documents");
    press(&mut app, "Hide Documents");
    press(&mut app, "Show Books");
    press(&mut app, "Hide Books");
    press(&mut app, "Done with filters");
    assert!(text(&app).contains("No matches"));
    press(&mut app, "Show all types");
    assert!(text(&app).contains(report) && text(&app).contains(book));
}

#[test]
fn clear_matching_search_preserves_the_library_editor_and_rejects_stale_actions() {
    use native_ui::dsl::TextFieldChange;
    let mut app = DesktopApp::open_locals(vec![fixture("report.docx"), fixture("table.rtf")]).unwrap();
    app.update(AppEvent::Opened(WindowMetrics::new(900, 700)));
    let (field, _) = editor(&app).unwrap();
    let visit = app.editor_visit().unwrap();
    for width in [900, 520] {
        app.update(AppEvent::Resized(WindowMetrics::new(width, 700)));
        assert!(!text(&app).contains("Clear search"));
        assert!(!app.committed(TextFieldChange { action: field, value: "report" }).is_empty());
        assert!(text(&app).contains("report.docx") && !text(&app).contains("table.rtf"));
        let old_clear = action(&app, "Clear search");
        assert!(!app.committed(TextFieldChange { action: field, value: "table" }).is_empty());
        assert!(app.update(AppEvent::Action(old_clear)).is_empty());
        assert_eq!(editor(&app), Some((field, "table".into())));
        press(&mut app, "Clear search");
        assert_eq!(editor(&app), Some((field, String::new())));
        assert_eq!(app.editor_visit(), Some(visit));
        assert!(text(&app).contains("report.docx") && text(&app).contains("table.rtf"));
    }
}

#[test]
fn switching_library_menus_preserves_query_and_retires_the_previous_choices() {
    use native_ui::dsl::TextFieldChange;

    let mut app = DesktopApp::open_locals(vec![fixture("report.docx"), fixture("table.rtf")]).unwrap();
    app.update(AppEvent::Opened(WindowMetrics::new(900, 700)));
    let (field, _) = editor(&app).unwrap();
    let visit = app.editor_visit();
    assert!(!app.committed(TextFieldChange { action: field, value: "report" }).is_empty());

    press(&mut app, "Filter documents");
    let visible_categories: Vec<_> = rows(&app).into_iter()
        .filter(|(label, id)| id.is_some() && label.starts_with("Hide "))
        .map(|(label, _)| label).collect();
    assert_eq!(visible_categories, ["Hide Documents", "Hide Presentations", "Hide Spreadsheets", "Hide Books"]);
    let hide = action(&app, "Hide Documents");
    assert!(!text(&app).contains("Name A–Z"));
    press(&mut app, "Sort documents");
    assert!(!text(&app).contains("Hide Documents"));
    assert!(app.update(AppEvent::Action(hide)).is_empty());
    let sort_choices = ["Type", "Name A–Z", "Name Z–A", "Recently modified (selected)"];
    let choices: Vec<_> = rows(&app).into_iter()
        .filter(|(label, id)| id.is_some() && sort_choices.contains(&label.as_str()))
        .map(|(label, _)| label).collect();
    assert_eq!(choices, sort_choices);

    let old_sort = action(&app, "Name Z–A");
    app.update(AppEvent::Resized(WindowMetrics::new(520, 400)));
    press(&mut app, "Filter documents");
    assert!(app.update(AppEvent::Action(old_sort)).is_empty());
    assert!(text(&app).contains("Done with filters"));
    press(&mut app, "Sort documents");
    press(&mut app, "Name A–Z");
    assert!(text(&app).contains("Sort documents · Name A–Z"));
    assert!(text(&app).contains("report.docx") && !text(&app).contains("table.rtf"));
    assert_eq!(editor(&app), Some((field, "report".into())));
    assert_eq!(app.editor_visit(), visit);

    press(&mut app, "Filter documents");
    let retired = action(&app, "Hide Documents");
    press(&mut app, "Recents");
    press(&mut app, "Library");
    assert!(app.update(AppEvent::Action(retired)).is_empty());
    assert!(text(&app).contains("report.docx") && !text(&app).contains("Done with filters"));
}
