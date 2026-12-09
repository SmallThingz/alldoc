//! Desktop binding of the same Shell, Home catalog, importer and Reader.
//! Qt owns native controls, focus and the event loop; this is not a second UI port.
use super::*;
use library::{Catalog, Category, HomeAction, IndexedDocument, Location, Refresh, Tab};
use reading_scene::LocalReaderActions;
use std::{path::PathBuf, sync::atomic::{AtomicU32, AtomicU64, Ordering}};

// A bounded batch owns four failure actions above Home's exclusive 0x8000_0000
// limit, also outside Reader, worksheet and terminal recovery ranges. Retiring
// a failure never lends its Back to a later error.
static NEXT_FAILURE: AtomicU32 = AtomicU32::new(0x8000_0000);
// Fresh controls on every mount, including reopening the same parked Reader.
static NEXT_READER: AtomicU32 = AtomicU32::new(0x8100_0000);
static NEXT_EDITOR_VISIT: AtomicU64 = AtomicU64::new(1);

enum EntryState {
    Parked(reading_scene::Reader),
    Active,
    Failed(document::OpenError),
    Retired,
}
struct Entry {
    title: String,
    display_title: Option<String>,
    category: Category,
    // Session-local catalog key, never a path, provider grant or reopen capability.
    key: String,
    state: EntryState,
}
impl Entry {
    fn name(&self) -> &str { self.display_title.as_deref().unwrap_or(&self.title) }
}
struct Failure {
    message: String,
    back: Option<ActionId>,
    previous: Option<usize>,
}

#[derive(Clone, Copy)]
enum FocusTarget { Action(ActionId), Entry(usize) }

#[derive(Default)]
pub struct DesktopApp {
    shell: Shell,
    entries: Vec<Entry>,
    active: Option<(usize, LocalReaderActions)>,
    previous: Option<usize>,
    failure: Option<Failure>,
    next_failure: u32,
    closed: bool,
    pending_focus: std::cell::Cell<Option<FocusTarget>>,
    editor_visit: Option<(ActionId, std::num::NonZeroU64)>,
}

impl DesktopApp {
    pub fn open_local(path: PathBuf) -> Result<Self, document::OpenError> {
        Self::open_locals(vec![path])
    }

    /// Decode one to four explicit local files once on the shared startup
    /// worker. The first failure aborts startup; later errors wait for their
    /// own Library admission. Each successful entry owns a distinct Reader,
    /// including when names or paths match. Reopening moves it, never rereads.
    pub fn open_locals(paths: Vec<PathBuf>) -> Result<Self, document::OpenError> {
        if paths.is_empty() || paths.len() > 4 {
            return Err(document::OpenError::Io(std::io::Error::new(
                std::io::ErrorKind::InvalidInput, "Expected one to four local documents")));
        }
        let multiple = paths.len() > 1;
        let titles: Vec<String> = paths.iter().map(|path| path.file_name()
            .map_or_else(|| "Local document".into(), |s| s.to_string_lossy().into_owned())).collect();
        let loaded = local_documents::load(paths)?;
        let next_failure = NEXT_FAILURE.fetch_update(Ordering::Relaxed, Ordering::Relaxed,
            |n| n.checked_add(4).filter(|end| *end < 0x8100_0000))
            .map_err(|_| document::OpenError::Io(std::io::Error::other("local action IDs exhausted")))?;
        let entries = titles.into_iter().zip(loaded).enumerate().map(|(index, (title, result))| {
            let display_title = multiple.then(|| {
                // A local basename may contain line/control characters. Only
                // normalize presentation; sorting/matching retains the basename.
                let name: String = title.chars().map(|c| if c.is_control() || matches!(c, '\u{2028}' | '\u{2029}') {
                    ' '
                } else { c }).collect();
                format!("Document {}: {name}", index + 1)
            });
            let (state, category) = match result {
                Ok(doc) => {
                    let category = match document::external_text_kind(&doc) {
                        Some(document::ExternalTextKind::Sheet) => Category::Spreadsheets,
                        Some(document::ExternalTextKind::Slides) => Category::Presentations,
                        Some(document::ExternalTextKind::Document) if matches!(doc.format.as_str(), "FB2" | "EPUB") => Category::Books,
                        _ => Category::Documents,
                    };
                    let mut reader = reading_scene::Reader::from_external(doc);
                    if let Some(name) = &display_title { reader.identify_local(name); }
                    (EntryState::Parked(reader), category)
                }
                Err(error) => (EntryState::Failed(error), Category::Documents),
            };
            Entry { title, display_title, category, key: format!("alldoc-local:{}", index + 1), state }
        }).collect();
        let mut app = Self { entries, next_failure, ..Self::default() };
        app.publish_catalog();
        app.shell.home.set_load(Refresh::Library, Load::Ready);
        app.shell.home.reduce(HomeAction::SelectTab(Tab::Library));
        Ok(app)
    }

    fn publish_catalog(&mut self) {
        // Do not renumber after consuming an error: remaining row identity and
        // Reader slots stay independent of sorting, title, and catalog epoch.
        let documents = self.entries.iter().enumerate()
            .filter(|(_, entry)| !matches!(entry.state, EntryState::Retired))
            .map(|(index, entry)| IndexedDocument {
                id: index as u64 + 1, hash: None, category: entry.category,
                canonical_uri: entry.key.clone(), locations: vec![Location {
                    uri: entry.key.clone(), title: entry.title.clone(), mime_hint: None,
                    modified_ms: 0, revision: 1, eligible: true,
                }],
            }).collect();
        let names = self.entries.iter().enumerate()
            .filter(|(_, entry)| !matches!(entry.state, EntryState::Retired))
            .filter_map(|(index, entry)| entry.display_title.as_ref().map(|name| (index as u64 + 1, name.clone())))
            .collect();
        self.shell.home.replace_labeled_catalog(Catalog {
            generation: self.shell.home.catalog().generation + 1, roots: vec![], documents,
        }, names);
    }

    fn restore(&mut self, index: usize) -> bool {
        let Some(entry) = self.entries.get_mut(index) else { return false; };
        if !matches!(entry.state, EntryState::Parked(_)) { return false; }
        let Ok(id) = NEXT_READER.fetch_update(Ordering::Relaxed, Ordering::Relaxed,
            |n| n.checked_add(3).filter(|end| *end < 0x8200_0000)) else {
                // Never reuse controls or promise a return we cannot install.
                // Keep the parked Readers until ordinary window close.
                self.failure = Some(Failure {
                    message: "Reader navigation identifiers exhausted. Close this window and restart the application.".into(),
                    back: None, previous: None,
                });
                return false;
            };
        let EntryState::Parked(reader) = std::mem::replace(&mut entry.state, EntryState::Active) else { unreachable!() };
        reader.begin_qt_visit();
        self.shell.route = Route::Reader(reader);
        self.pending_focus.set(Some(FocusTarget::Action(ActionId(id))));
        self.active = Some((index, LocalReaderActions {
            back: ActionId(id), previous: ActionId(id + 1), next: ActionId(id + 2),
        }));
        true
    }

    fn reconcile_editor(&mut self) {
        let action = if self.closed || self.failure.is_some() { None }
            else { match &self.shell.route {
                Route::Home(scene) if self.shell.home.owns(scene) => scene.editor_action(),
                _ => None,
            } };
        if self.editor_visit.map(|(old, _)| old) == action { return; }
        self.editor_visit = None; // Departure never leaves a reusable visit behind.
        if let Some(action) = action
            && let Ok(next) = NEXT_EDITOR_VISIT.fetch_update(Ordering::Relaxed, Ordering::Relaxed,
                |n| n.checked_add(1))
            && let Some(visit) = std::num::NonZeroU64::new(next)
        { self.editor_visit = Some((action, visit)); }
    }

    /// Local host mount identity, not an input or document capability.
    pub fn editor_visit(&self) -> Option<std::num::NonZeroU64> {
        self.editor_visit.map(|(_, visit)| visit)
    }

    pub fn update(&mut self, event: AppEvent) -> AppChanges {
        let changes = self.update_route(event);
        self.reconcile_editor();
        changes
    }

    fn update_route(&mut self, event: AppEvent) -> AppChanges {
        if self.closed { return AppChanges::NONE; }
        if event == AppEvent::Closed {
            self.closed = true;
            self.pending_focus.set(None);
            self.entries.clear(); self.active = None; self.previous = None; self.failure = None;
            return self.shell.update(event);
        }
        if let Some(failure) = &self.failure {
            return match event {
                AppEvent::Action(action) if Some(action) == failure.back => {
                    let previous = self.failure.take().unwrap().previous;
                    if !previous.is_some_and(|index| self.restore(index)) { self.shell.show_home(); }
                    AppChanges::ALL
                }
                // No hidden row, pager, ordinary Back or old error can consume
                // another entry or dismiss this occurrence's failure.
                AppEvent::Action(_) => AppChanges::NONE,
                AppEvent::Opened(_) | AppEvent::Resized(_) | AppEvent::WindowConfiguration(_) => {
                    self.shell.update(event);
                    AppChanges::ALL
                }
                _ => AppChanges::NONE,
            };
        }
        if let Some((index, controls)) = self.active && let AppEvent::Action(action) = event {
            if action == controls.back {
                self.active = None;
                if let Route::Reader(reader) = std::mem::replace(&mut self.shell.route, Route::Unmounted) {
                    self.entries[index].state = EntryState::Parked(reader);
                    self.previous = Some(index);
                }
                self.shell.show_home();
                self.pending_focus.set(Some(FocusTarget::Entry(index)));
                return AppChanges::ALL;
            }
            // Never pass another Reader's controls, including the legacy fixed
            // Back/pager IDs, to the currently mounted local Reader via Shell.
            let changed = match &mut self.shell.route {
                Route::Reader(reader) => reader.activate_local(action, controls),
                _ => false,
            };
            return if changed { AppChanges::ALL } else { AppChanges::NONE };
        }
        let was_reader = matches!(self.shell.route, Route::Reader(_));
        let changes = self.shell.update(event);
        if !was_reader && let Route::Reader(reader) = &self.shell.route {
            reader.begin_qt_visit();
            self.pending_focus.set(Some(FocusTarget::Action(BACK_TO_HOME)));
        }
        // A different, nonlocal Shell reader must not lend an older local
        // reader as the return destination for a later failed entry.
        if matches!(self.shell.route, Route::Reader(_)) && self.active.is_none() { self.previous = None; }
        // Home validates the published scene, catalog generation, revision,
        // scope and source before it issues this request. Never key by title.
        if let Route::NeedsHost { effect: HomeEffect::OpenDocument(source), .. } = &self.shell.route
            && source.revision == 1 && source.catalog_generation == self.shell.home.catalog().generation
            && let Some(index) = source.id.checked_sub(1).and_then(|n| usize::try_from(n).ok())
            && let Some(entry) = self.entries.get(index) && entry.key == source.uri
        {
            if self.restore(index) { return AppChanges::ALL; }
            if matches!(self.entries[index].state, EntryState::Failed(_)) {
                let EntryState::Failed(error) = std::mem::replace(&mut self.entries[index].state, EntryState::Retired) else { unreachable!() };
                let message = match error {
                    document::OpenError::Io(e) if e.kind() == std::io::ErrorKind::NotFound => "Document not found.",
                    document::OpenError::Io(e) if e.kind() == std::io::ErrorKind::PermissionDenied => "Document access denied.",
                    document::OpenError::Io(_) => "Unable to read this document.",
                    document::OpenError::Parse(_) => "Invalid or unsupported document.",
                };
                self.failure = Some(Failure { message: format!("{}: {message}", self.entries[index].name()),
                    back: Some(ActionId(self.next_failure)), previous: self.previous });
                self.pending_focus.set(Some(FocusTarget::Action(ActionId(self.next_failure))));
                self.next_failure += 1;
                // Consume this failed entry once. Drop its error and remove its
                // row, but retain every other Reader and the previous identity.
                self.publish_catalog();
                self.shell.show_home();
                return AppChanges::ALL;
            }
        }
        changes
    }

    /// The host must admit this borrowed settled change on its original field route.
    /// Hidden Reader/failure/closed routes cannot borrow a parked Home editor.
    pub fn committed(&mut self, change: native_ui::dsl::TextFieldChange<'_>) -> AppChanges {
        if self.closed || self.failure.is_some() { return AppChanges::NONE; }
        let changes = self.shell.committed_home(change);
        self.reconcile_editor();
        changes
    }

    /// Same Home declaration and editor identity as the terminal binding.
    /// The Qt runner supplies native settled-edit delivery; other routes are unchanged.
    pub fn with_editable_node<R>(&self, submit: impl FnOnce(&Node<'_>) -> R) -> Option<R> {
        if !self.closed && self.failure.is_none() && self.editor_visit.is_some()
            && let Route::Home(scene) = &self.shell.route && self.shell.home.owns(scene)
        { Some(scene.with_editable_node(submit)) }
        else { self.with_node(submit) }
    }

    pub fn with_node<R>(&self, submit: impl FnOnce(&Node<'_>) -> R) -> Option<R> {
        if self.closed { return None; }
        if let Some(failure) = &self.failure {
            let bounds = self.shell.metrics.bounds();
            let Some(back) = failure.back else {
                return Some(submit(&ui!(text(bounds, None, failure.message.as_str()))));
            };
            let split = (bounds.bottom / 2).min((80.0 * density(self.shell.configuration)) as i32);
            let label = failure.previous.map_or_else(|| "Back to Home".to_owned(),
                |index| format!("Back to document: {}", self.entries[index].name()));
            let nodes = [
                ui!(text(IRect::new(0, 0, bounds.right, split), None, &failure.message)),
                ui!(button(IRect::new(0, split, bounds.right, 2 * split), None, label.as_str(), back, true)),
            ];
            return Some(submit(&ui!(frame(bounds, None, &nodes))));
        }
        if let Some((_, controls)) = self.active && let Route::Reader(reader) = &self.shell.route {
            let bounds = self.shell.metrics.bounds();
            return Some(reader.with_local_node(bounds.right, bounds.bottom, self.shell.configuration,
                controls, ReaderPalette::Inherit, submit));
        }
        self.shell.with_node(ReaderPalette::Inherit, submit)
    }
}

pub(crate) fn present_frame(
    frame: native_ui::app::Frame<'_, native_ui::qt::QtHost<'_>>, root: &Node<'_>, focus: Option<ActionId>,
) -> Result<(), native_ui::qt::Error> {
    if let Some(action) = focus {
        let mut presented = frame.present_for_focus(root)?;
        let _ = presented.focus_action(action)?;
        Ok(())
    } else { frame.present(root) }
}
impl DesktopApp {
    fn present_qt(&self, frame: native_ui::app::Frame<'_, native_ui::qt::QtHost<'_>>) -> Result<(), native_ui::qt::Error> {
        let focus = self.pending_focus.get().and_then(|target| match target {
            FocusTarget::Action(action) => Some(action),
            FocusTarget::Entry(index) => match (&self.shell.route, self.entries.get(index)) {
                (Route::Home(scene), Some(entry)) => self.shell.home.current_document_action(scene, index as u64 + 1, &entry.key),
                _ => None,
            },
        });
        let result = if !self.closed && self.failure.is_none() && let Route::Reader(reader) = &self.shell.route {
            let bounds = self.shell.metrics.bounds();
            let (back, paging) = self.active.map_or((BACK_TO_HOME, None), |(_, c)| (c.back, Some([c.previous, c.next])));
            reader.present_qt(bounds.right, bounds.bottom, self.shell.configuration,
                back, paging, ReaderPalette::Inherit, frame, focus)
        } else if let Some(visit) = self.editor_visit() {
            self.with_editable_node(|root| {
                if let Some(action) = focus {
                    let mut presented = frame.present_qt_editor_for_focus(visit, root)?;
                    let _ = presented.focus_action(action)?;
                    Ok(())
                } else { frame.present_qt_editor(visit, root) }
            }).unwrap_or(Ok(()))
        } else { self.with_node(|root| present_frame(frame, root, focus)).unwrap_or(Ok(())) };
        if result.is_ok() { self.pending_focus.set(None); }
        result
    }
}
pub fn run(app: DesktopApp) -> Result<(), String> {
    let version = native_ui::qt::runtime_version();
    if !crate::qt_runtime::supported(version) {
        return Err(format!("Qt runtime {version:?} is unsupported: AllDoc requires Qt 6.9.2 or newer in the Qt 6 series (accessibility crash fix). No window was opened."));
    }
    native_ui::qt::run_with_text_fields(app, DesktopApp::update, DesktopApp::committed, DesktopApp::present_qt)
        .map_err(|error| error.to_string())
}
