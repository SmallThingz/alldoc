//! One maintained production Shell, explicit local batch, genuine Home admission.
#![cfg(all(feature="terminal",target_os="linux"))]
use alldoc_app::{document,terminal_app::TerminalApp};
use native_ui::{RenderTarget,app::{AppEvent,WindowMetrics},dsl::{ActionId,Content,Node},terminal::{TerminalMetrics,TerminalSurface,TerminalTheme}};
use std::path::{Path,PathBuf};
fn path(name:&str)->PathBuf { Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures").join(name) }
fn fb2()->PathBuf { Path::new(env!("CARGO_MANIFEST_DIR")).join("../documents/fixtures/fb2-visible-source.fb2") }
fn button(n:&Node<'_>,name:&str)->Option<ActionId> {
 match n.content {Content::Button{label,action,enabled:true,..} if label==name=>Some(action),Content::Frame{children}=>children.iter().find_map(|n|button(n,name)),_=>None}
}
fn action(app:&TerminalApp,name:&str)->ActionId {app.with_node(|n|button(n,name)).flatten().expect(name)}
fn text(app:&TerminalApp,s:&mut TerminalSurface)->String {
 app.with_node(|root| {
  let Content::Frame{children}=root.content else {panic!()};let cells=TerminalMetrics::default().cell_bounds(children[3].bounds);
  s.render(root).unwrap();s.present(&mut std::io::sink()).unwrap();let mut out=String::new();let mut row=String::new();
  for y in cells.top..cells.bottom {assert!(s.row_text(y as u16,&mut row));out.extend(row.chars().skip(cells.left as usize).take((cells.right-cells.left) as usize));out.push(' ');}
  out.split_whitespace().collect::<Vec<_>>().join(" ")
 }).unwrap()
}
fn size(cols:u16,rows:u16)->WindowMetrics {WindowMetrics::new(u32::from(cols)*8,u32::from(rows)*16)}
fn surface(cols:u16,rows:u16)->TerminalSurface {TerminalSurface::new(cols,rows,TerminalMetrics::default(),TerminalTheme::default()).unwrap()}
fn press(app:&mut TerminalApp,name:&str) {let a=action(app,name);assert!(!app.update(AppEvent::Action(a)).is_empty());}
#[test]
fn same_shell_rtf_docx_fb2_transitions_retire_cursor_cache_and_home_admission() {
 let mut app=TerminalApp::open_locals(vec![path("table.rtf"),path("report.docx"),fb2()]).unwrap();
 app.update(AppEvent::Opened(size(10,16)));let mut s=surface(10,16);
 assert_eq!(text(&app,&mut s),"Name Value");press(&mut app,"Next text");assert_eq!(text(&app,&mut s),"Sea 12");
 let retired_next=action(&app,"Previous text");press(&mut app,"Back to Home");
 assert!(app.update(AppEvent::Action(retired_next)).is_empty(),"retired reader action ran on Home");
 app.update(AppEvent::Resized(size(60,45)));s=surface(60,45);
 let open_b=action(&app,"Open a document");app.update(AppEvent::Action(open_b));
 assert_eq!(text(&app,&mut s),"Field notes and measurements","B inherited A cursor or projected text");
 assert!(app.update(AppEvent::Action(open_b)).is_empty(),"same Home action admitted twice");
 app.update(AppEvent::Opened(size(60,45)));assert_eq!(text(&app,&mut s),"Field notes and measurements","Opened consumed next item");
 assert!(app.with_node(|n|button(n,"Previous text")).flatten().is_none());
 press(&mut app,"Next text");assert_eq!(text(&app,&mut s),"Section 1");press(&mut app,"Back to Home");
 let open_c=action(&app,"Open a document");assert_ne!(open_b,open_c);
 assert!(app.update(AppEvent::Action(open_b)).is_empty(),"old Home action consumed C");
 app.update(AppEvent::Action(open_c));assert_eq!(text(&app,&mut s),"Harbour log");
 let mut all=Vec::new();loop {all.push(text(&app,&mut s));let Some(next)=app.with_node(|n|button(n,"Next text")).flatten() else {break};assert!(all.len()<32);app.update(AppEvent::Action(next));}
 assert_eq!(all.join(" "),"Harbour log Read the tide. Mind the shoals. The sea remembers. A sailor First light Last buoy Early April Mark Depth Amber Nine feet Back ashore.");
 assert!(!all.join(" ").contains("Catalogue"));
 for _ in 1..all.len() {press(&mut app,"Previous text");}assert_eq!(text(&app,&mut s),"Harbour log");
 press(&mut app,"Back to Home");assert!(app.with_node(|n|button(n,"Open a document")).flatten().is_none(),"exhausted queue advertised another open");
 app.update(AppEvent::Closed);assert!(app.with_node(|_|()).is_none());
 println!("same Shell: RTF terminal EOF -> Home -> DOCX byte0/heading -> Home -> {} FB2 pages, reverse, exhausted Home and close",all.len());
}
#[test]
fn pending_batch_close_and_failed_initial_open_do_not_install_a_reader() {
 let mut app=TerminalApp::open_locals(vec![path("table.rtf"),path("report.docx")]).unwrap();
 app.update(AppEvent::Closed);app.update(AppEvent::Opened(size(60,45)));
 assert!(app.with_node(|n|button(n,"Open a document")).flatten().is_none());
 assert!(app.with_node(|n|button(n,"Open Office guide example")).flatten().is_some());
 assert!(TerminalApp::open_locals(vec![path("missing.docx"),path("table.rtf")]).is_err());
 assert!(TerminalApp::open_locals(Vec::new()).is_err());
 assert!(TerminalApp::open_locals(vec![path("table.rtf");5]).is_err());
}
#[test]
fn local_fb2_uses_validated_content_not_filename_or_metadata() {
 let doc=std::thread::spawn(||document::open(&fb2(),&mut||false).unwrap()).join().unwrap();
 assert_eq!(doc.format,"FB2");assert!(!doc.truncated);assert_eq!(doc.sections[0].blocks.len(),13);
 for bytes in [b"<FictionBook xmlns='urn:wrong'><body><section><p>wrong</p></section></body></FictionBook>".as_slice(),b"not XML",b"<FictionBook>"] {
  assert!(document::load(bytes,"forged.fb2",&mut||false).is_err());
 }
}
