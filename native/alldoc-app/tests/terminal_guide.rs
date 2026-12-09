//! Full bundled Guide acceptance against the production app, not a parser fixture.
//! Separate Cargo integration target: do not rebuild the app as a unit-test crate.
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

#[derive(Debug, PartialEq, Eq)]
struct Page { painted: String, previous: Option<ActionId>, next: Option<ActionId>, back: ActionId }

fn paint(app: &TerminalApp, surface: &mut TerminalSurface, metrics: TerminalMetrics) -> Page {
    app.with_node(|root| {
        let Content::Frame { children } = root.content else { panic!("actual reader frame") };
        // The original ReaderSectionLayout body, excluding header and navigation.
        let cells = metrics.cell_bounds(children[3].bounds);
        assert!(!cells.is_empty());
        surface.render(root).unwrap();
        surface.present(&mut std::io::sink()).unwrap();
        let mut painted=String::new();let mut row=String::new();
        for y in cells.top..cells.bottom {
            assert!(surface.row_text(y as u16, &mut row));
            let body=&row[cells.left as usize..cells.right as usize];
            assert!(body.is_ascii());painted.push_str(body);painted.push(' ');
        }
        Page { painted:painted.split_ascii_whitespace().collect::<Vec<_>>().join(" "),
            previous:button(root,"Previous text"),next:button(root,"Next text"),
            back:button(root,"Back to Home").expect("real Back action") }
    }).expect("mounted Guide")
}

#[test]
fn original_guide_cells_forward_reverse_return_and_stale_launch_at_both_heights() {
    const OPEN:&str="Open Office guide example";
    const AUTHORED:&str=concat!("AllDoc field guide Normal view scrolls vertically. ",
        "Present view shows one page at a time. Second page ",
        "Keep a notebook close and a reading list short.");
    for rows in [40,50] {
        let metrics=TerminalMetrics::new(8,16).unwrap();
        let mut surface=TerminalSurface::new(45,rows,metrics,TerminalTheme::default()).unwrap();
        let bounds=surface.viewport();
        let mut app=TerminalApp::default();
        app.update(AppEvent::Opened(WindowMetrics::new(bounds.right as u32,bounds.bottom as u32)));
        let launch=app.with_node(|n|button(n,OPEN)).flatten().expect("genuine Home Guide entry");
        assert!(!app.update(AppEvent::Action(launch)).is_empty());
        let mut pages=Vec::new();let mut last_next=None;
        loop {
            assert!(pages.len()<16,"45x{rows}: unbounded Guide navigation");
            let page=paint(&app,&mut surface,metrics);let next=page.next;
            pages.push(page);
            let Some(next)=next else { break };
            last_next=Some(next);assert!(!app.update(AppEvent::Action(next)).is_empty());
        }
        let text=pages.iter().map(|p|p.painted.as_str()).collect::<Vec<_>>().join(" ");
        assert_eq!(text.split_ascii_whitespace().collect::<Vec<_>>().join(" "),AUTHORED,"45x{rows}: lost/duplicated painted text");
        assert!(pages.last().unwrap().painted.ends_with("short."));
        if let Some(next)=last_next {
            assert!(app.update(AppEvent::Action(next)).is_empty(),"disabled final Next advanced");
            assert_eq!(paint(&app,&mut surface,metrics),*pages.last().unwrap());
        }
        for i in (1..pages.len()).rev() {
            let previous=paint(&app,&mut surface,metrics).previous.expect("visible Previous");
            assert!(!app.update(AppEvent::Action(previous)).is_empty());
            assert_eq!(paint(&app,&mut surface,metrics),pages[i-1],"45x{rows}: reverse page {i}");
        }
        assert!(paint(&app,&mut surface,metrics).previous.is_none());
        for page in pages.iter().skip(1) {
            let next=paint(&app,&mut surface,metrics).next.unwrap();
            assert!(!app.update(AppEvent::Action(next)).is_empty());
            assert_eq!(paint(&app,&mut surface,metrics),*page,"45x{rows}: second forward traversal");
        }
        let back=paint(&app,&mut surface,metrics).back;
        assert!(!app.update(AppEvent::Action(back)).is_empty());
        assert!(app.with_node(|n|button(n,OPEN)).flatten().is_some());
        assert!(app.update(AppEvent::Action(launch)).is_empty(),"retired Home launch replayed");
        let reopen = app.with_node(|n| button(n, OPEN)).flatten().unwrap();
        assert!(!app.update(AppEvent::Action(reopen)).is_empty());
        let first = paint(&app, &mut surface, metrics);
        assert_eq!(first.painted, pages[0].painted);
        assert!(app.update(AppEvent::Action(pages[0].next.unwrap())).is_empty());
        assert_eq!(paint(&app, &mut surface, metrics), first);
        assert!(!app.update(AppEvent::Action(first.next.unwrap())).is_empty());
        let second = paint(&app, &mut surface, metrics);
        assert_eq!(second.painted, pages[1].painted);
        assert!(app.update(AppEvent::Action(pages[1].previous.unwrap())).is_empty());
        assert_eq!(paint(&app, &mut surface, metrics), second);
        app.update(AppEvent::Closed);
        assert!(app.with_node(|_|()).is_none());
        assert!(app.update(AppEvent::Action(back)).is_empty());
        println!("45x{rows}: {} real Guide pages, full cells + reverse/forward + Back/stale/close",pages.len());
    }
}
