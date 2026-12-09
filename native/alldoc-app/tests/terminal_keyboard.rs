//! Uses the stock runner's production state/view/edit functions and real line editor.
#![cfg(all(feature = "terminal", target_os = "linux"))]
use alldoc_app::terminal_app::EditorBinding;
use native_ui::{app::{App, AppChanges, AppEvent, Frame}, dsl::{ActionId, Content, Node}, terminal::{
    TerminalEditorHost, TerminalEditorKey, TerminalEditorOwner, TerminalEditorReply, TerminalHost,
    TerminalHostError, TerminalInput, TerminalLineEditor, TerminalMetrics, TerminalSession,
    TerminalSurface, TerminalTheme,
}};
use std::{cell::{Cell,RefCell}, io::{self,Write}, rc::Rc};

#[derive(Clone,Default)]
struct Output(Rc<RefCell<Vec<u8>>>);
impl Write for Output {
    fn write(&mut self,b:&[u8])->io::Result<usize>{self.0.borrow_mut().extend_from_slice(b);Ok(b.len())}
    fn flush(&mut self)->io::Result<()>{Ok(())}
}
type Host=TerminalEditorHost<Output>;
type Mounted=App<EditorBinding,fn(&mut EditorBinding,AppEvent)->AppChanges,
    fn(&EditorBinding,Frame<'_,Host>)->Result<(),TerminalHostError>>;
// Observation only; every actual key is handled by the original stock editor.
struct Observed { editor:TerminalLineEditor, calls:Rc<Cell<usize>> }
impl TerminalEditorOwner for Observed {
    fn key(&mut self,k:TerminalEditorKey<'_>)->TerminalEditorReply<'_>{
        self.calls.set(self.calls.get()+1);self.editor.key(k)
    }
}
fn button(node:&Node<'_>,label:&str)->Option<ActionId>{
    match node.content {
        Content::Button {label:l,action,enabled:true,..} if l==label=>Some(action),
        Content::Frame {children}=>children.iter().find_map(|c|button(c,label)), _=>None,
    }
}
fn field(node:&Node<'_>)->Option<(ActionId,String)>{
    match node.content {
        Content::TextField {field}=>Some((field.action,field.field.value.to_owned())),
        Content::Frame {children}=>children.iter().find_map(field),_=>None,
    }
}
fn sample(app:&Mounted)->Option<(u64,ActionId,String)>{
    app.state().with_node(|visit,node|visit.zip(field(node)).map(|(v,(a,t))|(v,a,t))).flatten()
}
fn action(app:&mut Mounted,host:&mut Host,label:&str){
    let id=app.state().with_node(|_,n|button(n,label)).flatten().expect(label);
    app.action(id,host).unwrap();
}
fn send(app:&mut Mounted,host:&mut Host,owner:&mut Observed,decoder:&mut TerminalInput,bytes:&[u8]){
    decoder.feed(bytes,|e|host.dispatch(app,e,owner,EditorBinding::edit).unwrap());
}
fn focus(app:&mut Mounted,host:&mut Host,owner:&mut Observed,decoder:&mut TerminalInput){
    let before=owner.calls.get();
    for _ in 0..32 {
        send(app,host,owner,decoder,b"\x1b[C"); // logical movement; no edit/activation
        if owner.calls.get()!=before{return}
        send(app,host,owner,decoder,b"\t");
    }
    panic!("actual Tab traversal never reached the current Home editor");
}

#[test]
fn real_keyboard_canonical_repaint_resize_back_return_and_close(){
    let output=Output::default();let inspect=output.clone();
    let surface=TerminalSurface::new(60,45,TerminalMetrics::default(),TerminalTheme::default()).unwrap();
    let mut host=TerminalHost::new(surface,TerminalSession::enter(output,false).unwrap()).with_committed_editor();
    let mut app:Mounted=App::new(EditorBinding::default(),EditorBinding::update,EditorBinding::view);
    app.open(host.window_metrics(),&mut host).unwrap();
    action(&mut app,&mut host,"Library");
    let mut owner=Observed {editor:TerminalLineEditor::new(),calls:Rc::new(Cell::new(0))};
    let mut decoder=TerminalInput::new(false);
    focus(&mut app,&mut host,&mut owner,&mut decoder);
    let canonical="界".repeat(126)+"🚀";
    send(&mut app,&mut host,&mut owner,&mut decoder,canonical.as_bytes());
    let (visit,id,value)=sample(&app).unwrap();assert_eq!(value,canonical);
    send(&mut app,&mut host,&mut owner,&mut decoder,b"x");
    assert_eq!(sample(&app),Some((visit,id,canonical.clone())));
    // The rejected overflow proposal must not become the next editing base.
    send(&mut app,&mut host,&mut owner,&mut decoder,b"\x7f");
    let shorter="界".repeat(126);assert_eq!(sample(&app),Some((visit,id,shorter.clone())));
    let size=host.resize(60,40).unwrap();app.resize(size,&mut host).unwrap();
    assert_eq!(sample(&app),Some((visit,id,shorter.clone())));
    action(&mut app,&mut host,"Settings");assert!(sample(&app).is_none());
    let calls=owner.calls.get();send(&mut app,&mut host,&mut owner,&mut decoder,b"z");
    assert_eq!(owner.calls.get(),calls,"departed field still received a key");
    // Settings exposes the original Back button: activate it via actual VT keys.
    send(&mut app,&mut host,&mut owner,&mut decoder,b"\t\r");
    let (new_visit,new_id,value)=sample(&app).expect("keyboard Back restored Home");
    assert!(new_visit>visit);assert_eq!(new_id,id);assert_eq!(value,shorter);
    focus(&mut app,&mut host,&mut owner,&mut decoder);
    send(&mut app,&mut host,&mut owner,&mut decoder,b"!");
    assert_eq!(sample(&app).unwrap().2,shorter+"!");
    app.close();host.retire_editor();assert!(sample(&app).is_none());
    let calls=owner.calls.get();send(&mut app,&mut host,&mut owner,&mut decoder,b"late");
    assert_eq!(owner.calls.get(),calls);host.finish().unwrap();
    let bytes=inspect.0.borrow();assert!(bytes.len()>100);
    assert!(bytes.ends_with(b"\x1b[?1049l"),"original session must restore its screen modes");
}

#[test]
fn library_shows_the_full_sort_caption_in_terminal_cells() {
    use alldoc_app::terminal_app::TerminalApp;
    use native_ui::{app::WindowMetrics, RenderTarget};

    for (columns, rows) in [(60, 45), (92, 25)] {
        let mut surface = TerminalSurface::new(columns, rows, TerminalMetrics::default(),
            TerminalTheme::default()).unwrap();
        let bounds = surface.viewport();
        let mut app = TerminalApp::default();
        app.update(AppEvent::Opened(WindowMetrics::new(bounds.right as u32, bounds.bottom as u32)));
        let library = app.with_node(|node| button(node, "Library")).flatten().unwrap();
        app.update(AppEvent::Action(library));
        app.with_node(|node| (&mut surface).render(node)).unwrap().unwrap();

        let mut row = String::new();
        let mut visible = String::new();
        for y in 0..rows {
            surface.row_text(y, &mut row);
            visible.push_str(row.trim_end());
            visible.push('\n');
        }
        for word in ["Sort documents", "Recently", "modified"] {
            assert!(visible.contains(word), "Missing {word} at {columns} columns:\n{visible}");
        }
    }
}

#[test]
fn selected_home_tab_paints_its_whole_state_inside_the_dock() {
    use alldoc_app::terminal_app::TerminalApp;
    use native_ui::{IRect, RenderTarget, app::WindowMetrics};
    fn slot(node: &Node<'_>, x: i32, y: i32, wanted: &str) -> Option<IRect> {
        let r = node.bounds;
        match node.content {
            Content::Button { label, .. } if label == wanted => Some(IRect::new(
                x + r.left, y + r.top, x + r.right, y + r.bottom)),
            Content::Frame { children } => children.iter().find_map(|n| slot(n, x + r.left, y + r.top, wanted)),
            _ => None,
        }
    }
    for columns in [45, 80] {
        let metrics = TerminalMetrics::default();
        let mut surface = TerminalSurface::new(columns, 40, metrics, TerminalTheme::default()).unwrap();
        let bounds = surface.viewport();
        let mut app = TerminalApp::default();
        app.update(AppEvent::Opened(WindowMetrics::new(bounds.right as u32, bounds.bottom as u32)));
        for (index, title) in ["Recents", "Library", "Folders"].into_iter().enumerate() {
            if index != 0 {
                let id = app.with_node(|root| button(root, title)).flatten().unwrap();
                app.update(AppEvent::Action(id));
            }
            let label = format!("{title} (selected)");
            let cells = app.with_node(|root| {
                let rect = slot(root, 0, 0, &label).expect("selected tab");
                surface.render(root).unwrap();
                metrics.cell_bounds(rect)
            }).unwrap();
            surface.present(&mut std::io::sink()).unwrap();
            let mut row = String::new();
            let mut words = Vec::new();
            for y in cells.top..cells.bottom {
                assert!(surface.row_text(y as u16, &mut row));
                // The tab bar has only ASCII captions.
                let segment: String = row.chars().skip(cells.left as usize)
                    .take((cells.right - cells.left) as usize).collect();
                words.extend(segment.split_whitespace().map(str::to_owned));
            }
            assert_eq!(words.join(" "), label, "cropped selection in {columns}-column dock");
        }
    }
}
