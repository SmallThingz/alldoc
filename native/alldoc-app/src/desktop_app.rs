//! Desktop binding of the same Shell, Home catalog, importer and Reader.
//! Qt owns native controls, focus and the event loop; this is not a second UI port.
use super::*;
use library::{Catalog, Category, HomeAction, IndexedDocument, Location, Refresh, Tab};
use std::path::PathBuf;

// An app-local catalog key, never a path, provider grant or reopen capability.
const LOCAL_ENTRY: &str = "alldoc-local:1";

#[derive(Default)]
pub struct DesktopApp {
    shell: Shell,
    parked: Option<reading_scene::Reader>,
    reading_local: bool,
    closed: bool,
}

impl DesktopApp {
    /// Decode an explicitly supplied regular file once on the shared startup
    /// worker, before the GUI starts. Home owns the selection; reopening its
    /// entry moves the retained Reader (and page), with no second read or clone.
    pub fn open_local(path: PathBuf) -> Result<Self, document::OpenError> {
        let title = path.file_name().map_or_else(|| "Local document".into(), |s| s.to_string_lossy().into_owned());
        let mut loaded = local_documents::load(vec![path])?;
        let doc = loaded.pop_front().expect("one admitted local document")?;
        let mut app = Self::default();
        app.parked = Some(reading_scene::Reader::from_external(doc));
        app.shell.home.replace_catalog(Catalog { generation: 1, roots: vec![], documents: vec![IndexedDocument {
            id: 1, hash: None, category: Category::Documents, canonical_uri: LOCAL_ENTRY.into(),
            locations: vec![Location { uri: LOCAL_ENTRY.into(), title, mime_hint: None,
                modified_ms: 0, revision: 1, eligible: true }],
        }] });
        app.shell.home.set_load(Refresh::Library, Load::Ready);
        app.shell.home.reduce(HomeAction::SelectTab(Tab::Library));
        Ok(app)
    }

    pub fn update(&mut self, event: AppEvent) -> AppChanges {
        if self.closed { return AppChanges::NONE; }
        if event == AppEvent::Closed {
            self.closed = true;
            self.parked = None;
            self.reading_local = false;
            return self.shell.update(event);
        }
        if event == AppEvent::Action(BACK_TO_HOME) && self.reading_local {
            if let Route::Reader(reader) = std::mem::replace(&mut self.shell.route, Route::Unmounted) {
                self.parked = Some(reader);
            }
            self.reading_local = false;
            self.shell.show_home();
            return AppChanges::ALL;
        }
        let changes = self.shell.update(event);
        // Shell's existing Home activation validates the scene and the exact
        // catalog generation/revision before it can produce this request.
        if let Route::NeedsHost(HomeEffect::OpenDocument(source)) = &self.shell.route
            && source.id == 1 && source.uri == LOCAL_ENTRY && source.revision == 1
            && source.catalog_generation == self.shell.home.catalog().generation
            && let Some(reader) = self.parked.take()
        {
            self.shell.route = Route::Reader(reader);
            self.reading_local = true;
            return AppChanges::ALL;
        }
        changes
    }

    pub fn with_node<R>(&self, submit: impl FnOnce(&Node<'_>) -> R) -> Option<R> {
        if self.closed { return None; }
        self.shell.with_node(ReaderPalette::Inherit, submit)
    }
}

pub fn run(app: DesktopApp) -> Result<(), native_ui::qt::Error> {
    native_ui::qt::run(app, DesktopApp::update, |app, frame| {
        app.with_node(|root| frame.present(root)).unwrap_or(Ok(()))
    })
}
