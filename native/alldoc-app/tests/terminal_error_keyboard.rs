//! Real importer, stock terminal host and VT decoder; output is an in-memory terminal.
//! This does not attest a physical TTY, OS input method or Android keyboard.
#![cfg(all(feature = "terminal", target_os = "linux"))]
use alldoc_app::terminal_app::{EditorBinding, TerminalApp};
use native_ui::{RenderTarget, app::{App, AppChanges, AppEvent, Frame}, dsl::{ActionId, Content, Node}, terminal::{
    TerminalEditorHost, TerminalEditorKey, TerminalEditorOwner, TerminalEditorReply,
    TerminalHost, TerminalHostError, TerminalInput, TerminalLineEditor, TerminalMetrics,
    TerminalSession, TerminalSurface, TerminalTheme,
}};
use std::{cell::{Cell, RefCell}, io::{self, Write}, path::{Path, PathBuf}, rc::Rc};

#[derive(Clone, Default)]
struct Output(Rc<RefCell<Vec<u8>>>);
impl Write for Output {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        self.0.borrow_mut().extend_from_slice(bytes); Ok(bytes.len())
    }
    fn flush(&mut self) -> io::Result<()> { Ok(()) }
}
type Host = TerminalEditorHost<Output>;
type Mounted = App<EditorBinding, fn(&mut EditorBinding, AppEvent) -> AppChanges,
    fn(&EditorBinding, Frame<'_, Host>) -> Result<(), TerminalHostError>>;
struct Observed { editor: TerminalLineEditor, keys: Rc<Cell<usize>> }
impl TerminalEditorOwner for Observed {
    fn key(&mut self, key: TerminalEditorKey<'_>) -> TerminalEditorReply<'_> {
        self.keys.set(self.keys.get() + 1); self.editor.key(key)
    }
}
fn fixture(name: &str) -> PathBuf { Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures").join(name) }
fn button(node: &Node<'_>, label: &str) -> Option<ActionId> {
    match node.content {
        Content::Button { label: actual, action, enabled: true, .. } if actual == label => Some(action),
        Content::Frame { children } => children.iter().find_map(|n| button(n, label)),
        _ => None,
    }
}
fn action(app: &mut Mounted, host: &mut Host, label: &str) {
    let id = app.state().with_node(|_, n| button(n, label)).flatten().expect(label);
    app.action(id, host).unwrap();
}
fn send(app: &mut Mounted, host: &mut Host, owner: &mut Observed, input: &mut TerminalInput, bytes: &[u8]) {
    input.feed(bytes, |event| host.dispatch(app, event, owner, EditorBinding::edit).unwrap());
}
fn paint(app: &Mounted) -> Vec<String> {
    let mut surface = TerminalSurface::new(60, 22, TerminalMetrics::default(), TerminalTheme::default()).unwrap();
    app.state().with_node(|_, n| surface.render(n).unwrap()).unwrap();
    surface.present(&mut io::sink()).unwrap();
    (0..22).map(|row| { let mut line = String::new(); assert!(surface.row_text(row, &mut line)); line }).collect()
}

#[test]
fn keyboard_error_back_restores_the_live_reader_not_a_home_editor() {
    let missing = fixture("missing-keyboard-recovery.docx"); assert!(!missing.exists());
    let loaded = TerminalApp::open_locals(vec![fixture("report.docx"), missing]).unwrap();
    let output = Output::default(); let inspect = output.clone();
    let surface = TerminalSurface::new(60, 22, TerminalMetrics::default(), TerminalTheme::default()).unwrap();
    let mut host = TerminalHost::new(surface, TerminalSession::enter(output, false).unwrap()).with_committed_editor();
    let mut app: Mounted = App::new(EditorBinding::from(loaded), EditorBinding::update, EditorBinding::view);
    app.open(host.window_metrics(), &mut host).unwrap();
    for n in 0..12 {
        if paint(&app).join("\n").contains("continued") { break; }
        assert!(n < 11); action(&mut app, &mut host, "Next text");
    }
    let anchored = paint(&app);
    assert!(anchored.join("\n").contains("Selected document (DOCX)"));
    assert!(anchored.join("\n").contains("continued"));
    action(&mut app, &mut host, "Back to Home");
    if app.state().with_node(|_, n| button(n, "Library")).flatten().is_some() {
        action(&mut app, &mut host, "Library");
    }
    let mut owner = Observed { editor: TerminalLineEditor::new(), keys: Rc::new(Cell::new(0)) };
    let mut input = TerminalInput::new(false);
    for n in 0..32 {
        let before = owner.keys.get();
        send(&mut app, &mut host, &mut owner, &mut input, b"\x1b[C");
        if owner.keys.get() != before { break; }
        assert!(n < 31, "Tab never reached the real Home field");
        send(&mut app, &mut host, &mut owner, &mut input, b"\t");
    }
    action(&mut app, &mut host, "Open a document");
    let failed = paint(&app); assert!(failed.join("\n").contains("Document not found."));
    assert!(!failed.join("\n").contains("Selected document"));
    let keys = owner.keys.get();
    send(&mut app, &mut host, &mut owner, &mut input, b"stale field text");
    assert_eq!(owner.keys.get(), keys, "error route lent input to a departed Home field");
    assert_eq!(paint(&app), failed);
    // The relevant transition is exclusively keyboard driven, not an action-ID shortcut.
    send(&mut app, &mut host, &mut owner, &mut input, b"\t");
    let before_enter = inspect.0.borrow().len();
    send(&mut app, &mut host, &mut owner, &mut input, b"\r");
    assert!(inspect.0.borrow().len() > before_enter, "keyboard Back restored state without repainting the mounted host");
    assert!(app.state().with_node(|_, n| button(n, "Back to Home")).flatten().is_some(),
        "keyboard error Back did not restore the original Reader route");
    assert_eq!(paint(&app), anchored, "keyboard Back changed format, paragraph or scroll anchor");
    assert_eq!(owner.keys.get(), keys, "Back was misrouted to the old editor");
    action(&mut app, &mut host, "Previous text"); assert_ne!(paint(&app), anchored);
    action(&mut app, &mut host, "Next text"); assert_eq!(paint(&app), anchored);
    app.close(); host.retire_editor(); host.finish().unwrap();
    assert!(inspect.0.borrow().ends_with(b"\x1b[?1049l"));
}
