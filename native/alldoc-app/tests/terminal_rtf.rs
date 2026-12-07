//! Retained importer-owned RTF payloads, now through actual --open's product path.
//! table.rtf: rtf.rs::table_cells_rows_and_typographic_quotes_remain_readable.
//! codepage.rtf: rtf.rs::codepage_body_bytes_survive_escapes_and_group_flushes.
//! Both payloads materialized byte-for-byte from the original first-party tests.
#![cfg(all(feature = "terminal", target_os = "linux"))]
use alldoc_app::{document,terminal_app::TerminalApp};
use native_ui::{RenderTarget, app::{AppEvent, WindowMetrics}, dsl::{ActionId, Content, Node},
    terminal::{TerminalMetrics, TerminalSurface, TerminalTheme}};

fn fixture(name:&str)->std::path::PathBuf {
    std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures").join(name)
}
fn button(node:&Node<'_>,label:&str)->Option<ActionId> {
    match node.content {
        Content::Button { label:l,action,enabled:true,.. } if l==label => Some(action),
        Content::Frame { children } => children.iter().find_map(|n|button(n,label)),
        _=>None,
    }
}
fn normalize(s:&str)->String { s.split_whitespace().collect::<Vec<_>>().join(" ") }
#[derive(Debug,PartialEq,Eq)]
struct Page { body:String,previous:Option<ActionId>,next:Option<ActionId>,back:ActionId }
fn paint(app:&TerminalApp,surface:&mut TerminalSurface,metrics:TerminalMetrics)->Page {
    app.with_node(|root| {
        let Content::Frame { children }=root.content else {panic!("actual Reader frame")};
        let cells=metrics.cell_bounds(children[3].bounds);assert!(!cells.is_empty());
        surface.render(root).unwrap();surface.present(&mut std::io::sink()).unwrap();
        let mut body=String::new();let mut row=String::new();
        for y in cells.top..cells.bottom {
            assert!(surface.row_text(y as u16,&mut row));
            // Both retained fixtures contain only one-cell characters, not UTF-8 byte columns.
            body.extend(row.chars().skip(cells.left as usize).take((cells.right-cells.left) as usize));body.push(' ');
        }
        Page {body:normalize(&body),previous:button(root,"Previous text"),next:button(root,"Next text"),
            back:button(root,"Back to Home").unwrap()}
    }).unwrap()
}
fn qualify(name:&str,expected:&str) {
    let path=fixture(name);
    let raw=std::thread::spawn(move||document::open(&path,&mut||false).unwrap()).join().unwrap();
    assert_eq!(raw.format,"RTF");
    assert_eq!(raw.sections.into_iter().flat_map(|s|s.blocks).map(|b|b.text).collect::<Vec<_>>().join("\n"),expected,
        "original decoder's assertion must remain true, including tabs and codepage text");
    for (columns,rows) in [(60,45),(10,16)] {
        let metrics=TerminalMetrics::default();
        let mut surface=TerminalSurface::new(columns,rows,metrics,TerminalTheme::default()).unwrap();
        let bounds=surface.viewport();let size=WindowMetrics::new(bounds.right as u32,bounds.bottom as u32);
        let mut app=TerminalApp::open_local(fixture(name)).unwrap();app.update(AppEvent::Opened(size));
        let mut pages=Vec::new();
        loop {
            assert!(pages.len()<32,"small retained fixture must terminate");
            let page=paint(&app,&mut surface,metrics);let next=page.next;pages.push(page);
            let Some(next)=next else {break};assert!(!app.update(AppEvent::Action(next)).is_empty());
        }
        let actual=normalize(&pages.iter().map(|p|p.body.as_str()).collect::<Vec<_>>().join(" "));
        assert_eq!(actual,normalize(&expected.replace('\t'," ")),"{name} {columns}x{rows}");
        assert!(!actual.contains('\u{fffd}'),"supported RTF text became replacement glyphs");
        for i in (1..pages.len()).rev() {
            app.update(AppEvent::Action(pages[i].previous.unwrap()));
            assert_eq!(paint(&app,&mut surface,metrics),pages[i-1]);
        }
        // Reflow must keep the same authored first byte, not a projected-byte cursor.
        app.update(AppEvent::Resized(WindowMetrics::new(480,720)));
        surface=TerminalSurface::new(60,45,metrics,TerminalTheme::default()).unwrap();
        assert_eq!(paint(&app,&mut surface,metrics).body,normalize(&expected.replace('\t'," ")));
        app.update(AppEvent::Action(pages[0].back));
        assert!(app.with_node(|n|button(n,"Open Office guide example")).flatten().is_some()); // never activate Guide
        app.update(AppEvent::Closed);assert!(app.with_node(|_|()).is_none());
        println!("{name} {columns}x{rows}: {} painted pages, exact decoded text, terminal projection, reverse, reflow, Back/close",pages.len());
    }
}
#[test]
fn retained_rtf_table_separators_are_blanks_not_replacement_glyphs() {
    qualify("table.rtf","Name\tValue\nSea\t12");
}
#[test]
fn retained_rtf_codepage_bytes_reach_the_real_reader_unchanged() {
    qualify("codepage.rtf","ï»¿Bell\nÿþAB\nþÿCD");
}
