//! Real local importer -> production Shell/Reader -> terminal cells, not a parser double.
//! fixtures/report.docx is the existing first-party corpus authored by
//! scripts/compare-renderer.py (100 observations, 21 x 4 table); no acquired document.
//! SHA256 09c2723e7e82cdc84c930e50f29e4802480e5ae754bbbf6cdc5c668dfda5858a.
#![cfg(all(feature = "terminal", target_os = "linux"))]
use alldoc_app::terminal_app::TerminalApp;
use native_ui::{RenderTarget, app::{AppEvent, WindowMetrics}, dsl::{ActionId, Content, Node},
    terminal::{TerminalMetrics, TerminalSurface, TerminalTheme}};

fn button(node: &Node<'_>, wanted: &str) -> Option<ActionId> {
    match node.content {
        Content::Button { label, action, enabled: true, .. } if label == wanted => Some(action),
        Content::Frame { children } => children.iter().find_map(|c| button(c, wanted)),
        _ => None,
    }
}
fn fixture() -> std::path::PathBuf {
    std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/report.docx")
}
fn normalized(text: &str) -> String { text.split_whitespace().collect::<Vec<_>>().join(" ") }
fn authored() -> String {
    let mut text = String::from("Field notes and measurements");
    for i in 1..=100 {
        if i % 20 == 1 { text.push_str(&format!(" Section {}", (i-1)/20+1)); }
        text.push_str(&format!(" Observation {i}."));
        for _ in 0..3 { text.push_str(" Café field notes compare dimensions, material and conditions. A second reading checks the result and records remaining questions."); }
    }
    for i in 0..84 { text.push_str(&format!(" {i}: measured value")); }
    text
}
#[derive(Debug, PartialEq, Eq)]
struct Page { body: String, previous: Option<ActionId>, next: Option<ActionId>, back: ActionId }
fn paint(app: &TerminalApp, surface: &mut TerminalSurface, metrics: TerminalMetrics) -> Page {
    app.with_node(|root| {
        let Content::Frame { children } = root.content else { panic!("real Reader frame") };
        let cells = metrics.cell_bounds(children[3].bounds);
        assert!(!cells.is_empty());
        surface.render(root).unwrap(); surface.present(&mut std::io::sink()).unwrap();
        let mut text = String::new(); let mut row = String::new();
        for y in cells.top..cells.bottom {
            assert!(surface.row_text(y as u16, &mut row));
            // This authored fixture has one-cell characters (including é), not byte columns.
            text.extend(row.chars().skip(cells.left as usize).take((cells.right-cells.left) as usize));
            text.push(' ');
        }
        Page { body: normalized(&text), previous: button(root,"Previous text"), next: button(root,"Next text"),
            back: button(root,"Back to Home").expect("real Back action") }
    }).expect("mounted document")
}
#[test]
fn report_docx_import_paints_all_observations_and_cells_in_order_and_reverses() {
    let metrics = TerminalMetrics::default();
    let mut surface = TerminalSurface::new(60,45,metrics,TerminalTheme::default()).unwrap();
    let bounds = surface.viewport();
    let size = WindowMetrics::new(bounds.right as u32,bounds.bottom as u32);
    let mut app = TerminalApp::open_local(fixture()).unwrap();
    assert!(app.with_node(|_|()).is_none(),"preview must wait for actual Opened");
    app.update(AppEvent::Opened(size));
    let mut pages = Vec::new();
    loop {
        assert!(pages.len()<512,"bounded report must terminate");
        let page = paint(&app,&mut surface,metrics); let next = page.next; pages.push(page);
        let Some(next) = next else { break };
        assert!(!app.update(AppEvent::Action(next)).is_empty());
    }
    assert_eq!(normalized(&pages.iter().map(|p|p.body.as_str()).collect::<Vec<_>>().join(" ")),authored(),
        "painted DOCX text must match the authored package: no omissions, duplicates or reordering");
    assert!(pages.last().unwrap().body.ends_with("83: measured value"));
    // Geometry and repeated open observations cannot restart the one-shot source.
    app.update(AppEvent::Resized(size)); app.update(AppEvent::Opened(size));
    assert_eq!(paint(&app,&mut surface,metrics),*pages.last().unwrap());
    for i in (1..pages.len()).rev() {
        let prev = paint(&app,&mut surface,metrics).previous.unwrap();
        assert!(!app.update(AppEvent::Action(prev)).is_empty());
        assert_eq!(paint(&app,&mut surface,metrics),pages[i-1],"reverse page {i}");
    }
    assert!(paint(&app,&mut surface,metrics).previous.is_none());
    let back = pages[0].back;
    app.update(AppEvent::Action(back));
    assert!(app.with_node(|n|button(n,"Open Office guide example")).flatten().is_some(),"Back restored Home; Guide not opened");
    app.update(AppEvent::Opened(size));
    assert!(app.with_node(|n|button(n,"Open Office guide example")).flatten().is_some(),"document replayed after Back");
    app.update(AppEvent::Closed);
    assert!(app.with_node(|_|()).is_none());
    println!("{} production Reader pages: 100 observations, 5 section headings, 84 table cells, café, full reverse, resize/open non-replay, Back and close",pages.len());
}
#[test]
fn close_before_first_open_discards_startup_document_and_bad_paths_fail() {
    let mut app = TerminalApp::open_local(fixture()).unwrap();
    app.update(AppEvent::Closed);
    app.update(AppEvent::Opened(WindowMetrics::new(480,720)));
    assert!(app.with_node(|n|button(n,"Open Office guide example")).flatten().is_some());
    assert!(TerminalApp::open_local(fixture().with_file_name("does-not-exist.docx")).is_err());
    assert!(TerminalApp::open_local(fixture().parent().unwrap().to_path_buf()).is_err());
}
