//! AllDoc's NativeActivity entry and navigation for the mounted Rust scenes.
pub mod appearance;
pub mod document;
pub mod drafts;
#[cfg(all(target_os = "linux", any(feature = "terminal", feature = "desktop-qt")))]
mod local_documents;
#[cfg(all(target_os = "linux", feature = "desktop-qt"))]
pub mod desktop_app;
#[cfg(all(target_os = "linux", feature = "desktop-qt"))]
mod qt_runtime;
#[cfg(all(target_os = "android", feature = "external-document-picker"))]
mod external_picker;
#[cfg(all(target_os = "android", feature = "managed-document-editor"))]
mod managed_editor;
#[cfg(all(target_os = "android", feature = "managed-document-editor"))]
mod descriptor_flags;
#[cfg(all(target_os = "android", feature = "managed-document-editor"))]
pub use alldoc_documents::fuzzy::Java_app_smallthingz_alldoc_core_NativeFuzzy_matchesNative;
#[cfg(all(target_os = "android", feature = "managed-document-editor"))]
mod incoming_documents;
#[cfg(all(target_os = "android", feature = "managed-document-editor"))]
mod home_search;
pub mod formats;
pub mod interop;
pub mod library;
pub mod platform_contract;
pub mod reader;
pub mod reading_scene;
pub mod selection;
mod status_layout;
pub mod worksheet;

#[path = "../../render/core/src/reader_limits.rs"]
mod reader_limits;

use library::{Home, HomeEffect, Load, Scene};
use platform_contract::ContentUri;
use native_ui::{
    IRect,
    app::{AppChanges, AppEvent, AppHost, Frame, WindowConfiguration, WindowMetrics},
    dsl::{ActionId, Node},
    layout::LayoutDirection,
    ui,
};
use smallthingz_native_ui::alldoc::ReaderPalette;

// Outside the Home and Reader action ranges.
const BACK_TO_HOME: ActionId = ActionId(0xff00_0001);

enum Route {
    Unmounted,
    Home(Scene),
    Reader(reading_scene::Reader),
    #[cfg(all(target_os = "android", feature = "external-document-picker"))]
    External(external_picker::Flow),
    #[cfg(all(target_os = "android", feature = "external-pdf-reader", not(feature = "external-pdf-page")))]
    Pdf(external_picker::Page),
    #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
    ManagedEditor(managed_editor::Scene),
    NeedsHost {
        effect: HomeEffect,
        #[cfg(any(target_os = "android", test))]
        back: Option<std::num::NonZeroU32>,
    },
}

impl Route {
    fn needs_host(effect: HomeEffect) -> Self {
        Self::NeedsHost {
            effect,
            #[cfg(any(target_os = "android", test))]
            back: platform_contract::new_back_owner(),
        }
    }
}

#[cfg(all(target_os = "android", feature = "managed-document-editor"))]
enum HomeDraftWatch {
    Running(managed_editor::HomeWatch),
    Unavailable, // this visit is spent; only a genuine later Home may observe again
}

enum OpenRequest {
    Picker(Option<ContentUri>),
    #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
    Indexed(managed_editor::IndexedInput),
}

struct Shell {
    #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
    home_input: Option<incoming_documents::HomeInput>,
    #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
    editor: Option<(managed_editor::Editor, native_ui::android::ServiceWake)>,
    #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
    home_drafts: Option<HomeDraftWatch>,
    #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
    library_search: Option<managed_editor::LibrarySearch>,
    #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
    library_filters: Option<Result<managed_editor::LibraryFilters, ()>>,
    #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
    library_page: Option<(library::PageQuery, Option<managed_editor::PageRead>)>,
    #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
    displayed_library_read: Option<managed_editor::PageRead>,
    #[cfg(all(target_os = "android", feature = "external-pdf-zoom"))]
    zoom_gate: std::rc::Rc<external_picker::zoom_mount::Gate>,
    home: Home,
    route: Route,
    metrics: WindowMetrics,
    configuration: Option<WindowConfiguration>,
    host_direction: Option<LayoutDirection>,
}

impl Default for Shell {
    fn default() -> Self {
        Self {
            #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
            home_input: None,
            #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
            editor: None,
            #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
            home_drafts: None,
            #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
            library_search: None,
            #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
            library_filters: None,
            #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
            library_page: None,
            #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
            displayed_library_read: None,
            #[cfg(all(target_os = "android", feature = "external-pdf-zoom"))]
            zoom_gate: Default::default(),
            home: Home::session(cfg!(all(target_os = "android", feature = "external-document-picker"))),
            route: Route::Unmounted,
            metrics: WindowMetrics::new(0, 0),
            configuration: None,
            host_direction: None,
        }
    }
}

// Before the first resource sample (or after withdrawal), use unit scale.
// Resizing a window is not a density change.
fn density(config: Option<WindowConfiguration>) -> f32 {
    config.map_or(1.0, WindowConfiguration::density)
}

fn font_scale(config: Option<WindowConfiguration>) -> f32 {
    config.map_or(1.0, WindowConfiguration::font_scale)
}

#[cfg(all(target_os = "android", feature = "external-pdf-zoom"))]
fn zoom_scales(config: Option<WindowConfiguration>) -> Option<(f32, f32)> {
    config.map(|c| (c.density(), c.font_scale()))
}

#[cfg(all(target_os = "android", feature = "external-pdf-zoom"))]
fn update_zoom_controls(previous: Option<WindowConfiguration>, next: Option<WindowConfiguration>,
    geometry: impl FnOnce(Option<(f32, f32)>),
) -> AppChanges {
    let scales = zoom_scales(next);
    if zoom_scales(previous) == scales { return AppChanges::NONE; }
    // No sample means no zoom controls, even when the ordinary page still fits at unit scale.
    geometry(scales);
    AppChanges::ALL
}

#[cfg(all(target_os = "android", feature = "external-pdf-page"))]
fn pdf_system_dark(config: Option<WindowConfiguration>) -> Option<bool> {
    config.and_then(|c| c.system_dark)
}

impl Shell {
    /// Call only from the original active-registration initializer before Opened.
    /// Capture this Activity's already-bound editor owner and original result wake
    /// from the guarded UI-local initializer. A genuine action, worker projection
    /// or process-global lookup is not a substitute for this registration.
    #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
    fn install_managed_editor(&mut self, service: &managed_editor::Services,
        wake: &native_ui::android::ServiceWake) -> bool {
        if self.editor.is_some() || !matches!(self.route, Route::Unmounted) { return false; }
        self.home.filter_status(library::FilterStatus::Loading);
        self.home.indexed = Some(library::IndexedPages::default());
        self.home.set_load(library::Refresh::Library, Load::Ready);
        self.editor = Some((service.editor(), wake.clone()));
        true // only captures this registration; no hydration, observation or admission
    }

    #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
    fn sync_home_drafts(&mut self) -> bool {
        if !matches!(&self.route, Route::Home(scene) if self.home.owns(scene)) {
            self.retire_indexed_read();
            self.home_drafts = None; // revoke weak publishers before closing their exact watch
            // Withdrawing the Resume action is not a claim that the stored drafts are empty.
            self.home.observe_drafts(false);
            return false;
        }
        if let Some(observation) = &self.home_drafts {
            match observation {
                HomeDraftWatch::Running(watch) if !watch.is_open().unwrap_or(false) => {
                    self.home_drafts = Some(HomeDraftWatch::Unavailable);
                    return self.home.observe_drafts(false);
                }
                _ => return false, // redraw/tab changes retain this visit, never restart a failed one
            }
        }
        let Some((editor, wake)) = &self.editor else { return false; };
        let wake = wake.clone();
        self.home_drafts = Some(match editor.observe_home(move || wake.wake().is_ok()) {
            Ok(Some(watch)) => HomeDraftWatch::Running(watch),
            Ok(None) | Err(_) => HomeDraftWatch::Unavailable,
        });
        // No read/model error is translated into a fresh open, retry or empty snapshot.
        // The actual hydrated sample arrives through this Activity's existing ready callback.
        self.home.observe_drafts(false)
    }

    #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
    fn ready_home_drafts(&mut self) -> AppChanges {
        if !matches!(&self.route, Route::Home(scene) if self.home.owns(scene)) {
            return AppChanges::NONE;
        }
        let Some(HomeDraftWatch::Running(watch)) = &self.home_drafts else { return AppChanges::NONE; };
        let value = match watch.take() {
            Ok(Some(value)) => value,
            Ok(None) => return AppChanges::NONE,
            Err(_) => managed_editor::DraftAvailability::Unavailable,
        };
        let available = match value {
            managed_editor::DraftAvailability::Present => true,
            managed_editor::DraftAvailability::Absent => false,
            managed_editor::DraftAvailability::Unavailable => {
                self.home_drafts = Some(HomeDraftWatch::Unavailable);
                false // withdraw the action, preserve the actual model and accepted writes
            }
        };
        if !self.home.observe_drafts(available) { return AppChanges::NONE; }
        self.show_home();
        AppChanges::ALL
    }

    /// Apply only a settled change from the current published native/terminal field.
    /// Canonicalization can require repaint without advancing the route or editor.
    #[cfg(any(feature = "terminal", feature = "desktop-qt"))]
    fn committed_home(&mut self, change: native_ui::dsl::TextFieldChange<'_>) -> AppChanges {
        let Route::Home(scene) = &self.route else { return AppChanges::NONE; };
        if !self.home.owns(scene) { return AppChanges::NONE; }
        let Some(published) = scene.editor_value(change.action) else {
            return AppChanges::NONE;
        };
        let restore_published = published != change.value;
        if !self.home.edit(scene, change) {
            // A newline/over-limit paste may normalize to the existing query.
            // Republish that field even without a model change; otherwise the
            // editor policy need not receive the canonical text again.
            // Keep this scene/action/visit: no artificial navigation or edit.
            return if restore_published { AppChanges::ALL } else { AppChanges::NONE };
        }
        self.show_home();
        AppChanges::ALL
    }

    fn home_direction(&self) -> LayoutDirection {
        self.host_direction.unwrap_or(LayoutDirection::LeftToRight)
    }

    #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
    fn take_library_filters(&mut self) -> bool {
        let Some(result) = self.library_filters.as_ref().and_then(|binding| binding.as_ref().ok())
            .and_then(|binding| binding.take()) else { return false; };
        if let Some(mask) = result.filter(|mask| *mask != self.home.hidden_types()) { self.home.set_hidden_types(mask); }
        self.home.filter_status(library::FilterStatus::Ready);
        true
    }

    #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
    fn retire_indexed_read(&mut self) {
        self.library_page = None;
        self.displayed_library_read = None;
        if let Some(pages) = &mut self.home.indexed { pages.rows = None; pages.failed = None; }
    }

    #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
    fn bind_indexed_read(&mut self) -> bool {
        let Route::Home(scene) = &self.route else { return false; };
        let Some(key) = scene.page_query.as_ref() else { self.retire_indexed_read(); return false; };
        if self.library_page.as_ref().is_some_and(|(bound, _)| bound == key) { return false; }
        self.library_page = None;
        let Some(pages) = &mut self.home.indexed else { self.displayed_library_read = None; return false; };
        if self.displayed_library_read.is_some() && pages.rows.as_ref().is_some_and(|(shown, _)| shown == key) {
            pages.failed = None;
            return false;
        }
        let retrying = pages.failed.as_ref() == Some(key);
        let key = key.clone();
        if !pages.begin(&key) {
            self.displayed_library_read = None;
        }
        let read = self.editor.as_ref().and_then(|(editor, wake)| {
            let wake = wake.clone();
            editor.library_page(&key, move || wake.wake().is_ok()).ok().flatten()
        });
        let failed = read.is_none();
        if failed { self.home.finish_indexed_page(key.clone(), Err(())); }
        self.library_page = Some((key, read));
        failed || retrying
    }

    #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
    fn take_indexed_page(&mut self) -> bool {
        let Route::Home(scene) = &self.route else { return false; };
        let Some((key, read)) = &mut self.library_page else { return false; };
        if scene.page_query.as_ref() != Some(key) || !self.home.owns(scene) { return false; }
        let Some(result) = read.as_ref().and_then(managed_editor::PageRead::take) else { return false; };
        let completed = read.take();
        if result.is_ok() { self.displayed_library_read = completed; }
        self.home.finish_indexed_page(key.clone(), result);
        if self.home.indexed.as_ref().is_none_or(|pages| pages.rows.is_none()) {
            self.displayed_library_read = None;
        }
        true
    }

    fn home_scene(&self) -> Scene {
        let size = self.metrics;
        #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
        let editing = self.library_search.as_ref().filter(|f| f.editing.active).map(|f| f.action);
        #[cfg(not(all(target_os = "android", feature = "managed-document-editor")))]
        let editing = None;
        let direction = self.home_direction();
        #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
        let measure = |width, tab| self.editor.as_ref()?.0.home_tab_height(width, tab, direction == LayoutDirection::RightToLeft);
        #[cfg(not(all(target_os = "android", feature = "managed-document-editor")))]
        let measure = |_, _| None;
        #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
        let search = |action, width, limit| self.library_search.as_ref().filter(|f| f.action == action)?
            .preferred_height(width, limit, direction == LayoutDirection::RightToLeft);
        #[cfg(not(all(target_os = "android", feature = "managed-document-editor")))]
        let search = |_, _, _| None;
        self.home.measured_window_scene(size.width, size.height, density(self.configuration),
            font_scale(self.configuration), direction, &[], editing, measure, search)
    }

    fn show_home(&mut self) {
        #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
        if let Some((editor, wake)) = &self.editor {
            if self.library_filters.is_none() {
                let wake = wake.clone();
                let binding = editor.library_filters(move || wake.wake().is_ok()).ok().flatten().ok_or(());
                if binding.is_err() { self.home.filter_status(library::FilterStatus::Unavailable); }
                self.library_filters = Some(binding);
            }
            self.take_library_filters();
        }
        #[cfg(target_os = "android")]
        if !matches!(self.route, Route::Home(_)) {
            self.home.dismiss_menu();
            #[cfg(feature = "managed-document-editor")]
            { self.home_input = Some(incoming_documents::HomeInput::default()); }
        }
        #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
        self.prepare_idle_search();
        self.route = Route::Home(self.home_scene());
        #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
        {
            if self.bind_indexed_read() { self.route = Route::Home(self.home_scene()); }
            self.sync_home_input();
        }
    }

    #[cfg(any(test, not(all(target_os = "android", feature = "external-document-picker"))))]
    fn update(&mut self, event: AppEvent) -> AppChanges {
        self.reduce(event, |_| None)
    }

    #[cfg(all(target_os = "android", feature = "external-pdf-page"))]
    fn pdf_viewport(&mut self, size: WindowMetrics) {
        if let Route::External(flow) = &mut self.route {
            let bounds = size.bounds();
            #[cfg(feature = "external-pdf-zoom")]
            flow.zoom_geometry(bounds, zoom_scales(self.configuration));
            flow.viewport(bounds.right, bounds.bottom, (density(self.configuration), font_scale(self.configuration)), pdf_system_dark(self.configuration));
        }
    }

    #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
    fn store_library_mask(&mut self, mask: u8, previous_mask: u8) {
        if let Some(Ok(filters)) = &self.library_filters && !filters.store(mask).unwrap_or(false) {
            self.home.set_hidden_types(filters.take().flatten().unwrap_or(previous_mask));
            self.home.filter_status(library::FilterStatus::Unavailable);
            self.library_filters = Some(Err(()));
        }
    }

    fn reduce(&mut self, event: AppEvent, open_picker: impl FnOnce(OpenRequest) -> Option<Route>) -> AppChanges {
        #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
        let poll_search = match event {
            AppEvent::Action(_) => true,
            AppEvent::Checkbox(change) => matches!(&self.route, Route::Home(scene)
                if self.home.filter_change_mask(scene, change).is_some()),
            _ => false,
        };
        #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
        let mut editing_changed = false;
        #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
        let query = if poll_search {
            match self.poll_search() {
                Some((editor, Ok(managed_editor::SearchChange::Query { text, editing, text_changed, escaped }))) => {
                    editing_changed = self.observe_search_editing(editor, editing, escaped);
                    if let (AppEvent::Action(action), Route::Home(scene)) = (&event, &self.route)
                        && scene.superseded_search_header(editor, *action, text_changed || escaped) {
                        self.home.commit_search(editor, text);
                        self.show_home();
                        return AppChanges::ALL;
                    }
                    Some((editor, text))
                }
                Some((editor, change)) => {
                    self.apply_search_change(editor, change);
                    self.show_home();
                    return AppChanges::ALL;
                }
                None => None,
            }
        } else { None };
        #[cfg(not(all(target_os = "android", feature = "managed-document-editor")))]
        let query = None;
        #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
        if let AppEvent::Action(action) = event && self.search_control(action) { return AppChanges::ALL; }
        let changes = self.reduce_route(event, open_picker, query);
        #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
        {
            self.sync_home_input();
            if matches!(event, AppEvent::Closed) { self.home_drafts = None; self.editor = None; }
            if self.sync_home_drafts() || (editing_changed && changes == AppChanges::NONE && matches!(self.route, Route::Home(_))) {
                self.show_home();
                return AppChanges::ALL;
            }
        }
        changes
    }

    #[cfg(target_os = "android")]
    fn route_back_scope(&self) -> Option<native_ui::app::SystemBackScope> {
        self.back_owner().map(native_ui::app::SystemBackScope)
    }

    #[cfg(any(target_os = "android", test))]
    fn back_owner(&self) -> Option<std::num::NonZeroU32> {
        match &self.route {
            Route::Home(scene) => {
                let owner = self.home.menu_back_owner(scene);
                #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
                let owner = owner.or_else(|| self.current_search().and_then(|f| f.editing.back));
                owner
            }
            Route::NeedsHost { back, .. } => *back,
            #[cfg(target_os = "android")]
            Route::Reader(reader) => reader.home_back.map(|scope| scope.0),
            #[cfg(all(target_os = "android", feature = "external-document-picker"))]
            Route::External(flow) => flow.back_owner(),
            #[cfg(all(target_os = "android", feature = "external-pdf-reader", not(feature = "external-pdf-page")))]
            Route::Pdf(page) => page.home_back,
            _ => None,
        }
    }

    #[cfg(any(target_os = "android", test))]
    fn commit_back(&mut self, owner: std::num::NonZeroU32) -> AppChanges {
        if self.back_owner() != Some(owner) { return AppChanges::NONE; }
        if let Route::Home(scene) = &self.route {
            let dismissed = self.home.dismiss_menu_if_current(scene, owner);
            #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
            if !dismissed {
                // Sample the last edit before dismissal. Escape, retirement or a newer
                // editing visit may have superseded the claim since presentation.
                self.take_search_text();
                if let Some(field) = &mut self.library_search && field.dismiss_editing(managed_editor::DismissSearch::Back(owner)).is_err() {
                    self.library_search = None;
                }
            }
            #[cfg(not(all(target_os = "android", feature = "managed-document-editor")))]
            debug_assert!(dismissed);
        }
        self.show_home();
        AppChanges::ALL
    }

    fn reduce_route(&mut self, event: AppEvent, open_picker: impl FnOnce(OpenRequest) -> Option<Route>,
        query: Option<(ActionId, String)>) -> AppChanges {
        #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
        let previous_mask = self.home.hidden_types();
        match event {
            // A same-size repaint must retain the live Home actions/editor visit.
            AppEvent::Resized(size) if size == self.metrics &&
                matches!(&self.route, Route::Home(scene) if self.home.owns(scene)) => return AppChanges::ALL,
            AppEvent::Opened(size) | AppEvent::Resized(size) => {
                if (size.width, size.height) != (self.metrics.width, self.metrics.height) {
                    if let Route::Reader(reader) = &mut self.route { reader.invalidate_grid_layout(); }
                    #[cfg(all(target_os = "android", feature = "external-pdf-page"))]
                    self.pdf_viewport(size);
                }
                self.metrics = size;
                #[cfg(all(target_os = "android", feature = "external-document-picker"))]
                if let Route::External(flow) = &self.route && let Some(failure) = flow.failure() {
                    failure.remeasure(size.bounds(), density(self.configuration), font_scale(self.configuration));
                }
                if matches!(self.route, Route::Home(_) | Route::Unmounted) {
                    self.show_home();
                }
            }
            AppEvent::HostLayoutDirection(next) => {
                if matches!(self.route, Route::Unmounted) { return AppChanges::NONE; }
                let previous = self.home_direction();
                self.host_direction = next;
                if previous != self.home_direction() && self.shows_status() { return AppChanges::ALL; }
                if previous == self.home_direction() || !matches!(self.route, Route::Home(_)) {
                    return AppChanges::NONE;
                }
                self.show_home();
            }
            AppEvent::WindowConfiguration(next) => {
                if self.configuration == next { return AppChanges::NONE; }
                let previous = self.configuration;
                self.configuration = next;
                let resized = density(previous) != density(next);
                let font_changed = font_scale(previous) != font_scale(next);
                // Terminal failures are not a reader viewport, with or without
                // the zoom feature. Retire hidden offers before the next draw.
                #[cfg(all(target_os = "android", feature = "external-document-picker"))]
                if let Route::External(flow) = &self.route && let Some(failure) = flow.failure() {
                    failure.remeasure(self.metrics.bounds(), density(next), font_scale(next));
                }
                if self.shows_status() {
                    return if resized || font_changed { AppChanges::ALL } else { AppChanges::NONE };
                }
                #[cfg(all(target_os = "android", feature = "external-pdf-owned-input"))]
                if let Route::External(flow) = &self.route && flow.pdf_appearance_changes(pdf_system_dark(next)) {
                    // Invalidate before a result-ready callback can promote the old palette.
                    self.pdf_viewport(self.metrics);
                    return AppChanges::ALL;
                }
                #[cfg(all(target_os = "android", feature = "external-pdf-page"))]
                if !resized && let Route::External(flow) = &mut self.route {
                    let b = self.metrics.bounds();
                    #[cfg(feature = "external-pdf-zoom")]
                    let zoom = update_zoom_controls(previous, next, |scales| flow.reflow_zoom_controls(b, scales));
                    #[cfg(not(feature = "external-pdf-zoom"))]
                    let zoom = AppChanges::NONE;
                    if font_changed && flow.reflow_pdf_font(b.right, b.bottom, (density(next), font_scale(next))) {
                        return AppChanges::ALL;
                    }
                    return zoom;
                }
                let home_row = |sample| self.home.row_height(self.metrics.height, density(sample), font_scale(sample));
                #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
                let measures_tabs = self.editor.is_some();
                #[cfg(not(all(target_os = "android", feature = "managed-document-editor")))]
                let measures_tabs = false;
                let reflow = font_changed && (matches!(&self.route, Route::Reader(r) if r.uses_text_slices())
                    || (matches!(self.route, Route::Home(_)) && !resized && (measures_tabs || home_row(previous) != home_row(next))));
                if (!resized && !reflow) || matches!(self.route, Route::Unmounted) {
                    return AppChanges::NONE;
                }
                #[cfg(all(target_os = "android", feature = "external-pdf-page"))]
                if resized { self.pdf_viewport(self.metrics); }
                if let Route::Reader(reader) = &mut self.route { reader.invalidate_grid_layout(); }
                if matches!(self.route, Route::Home(_)) { self.show_home(); }
            }
            #[cfg(target_os = "android")]
            AppEvent::SystemBackCommitted(scope) => return self.commit_back(scope.0),
            #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
            AppEvent::Checkbox(change) => {
                let Route::Home(scene) = &self.route else { return AppChanges::NONE; };
                let Some(mask) = self.home.commit_filter_change(scene, change, query) else { return AppChanges::NONE; };
                self.store_library_mask(mask, previous_mask);
                self.show_home();
            }
            AppEvent::Action(action) => match &mut self.route {
                Route::Home(scene) => match self.home.activate_with_query(scene, action, query) {
                    #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
                    Some(HomeEffect::EditSearch { tab, editor, value }) => {
                        self.start_search(tab, editor, value);
                    }
                    Some(HomeEffect::OpenOfficeGuideExample) => {
                        let reader = reading_scene::Reader::open_example();
                        #[cfg(target_os = "android")]
                        let reader = reader.returning_home();
                        self.route = Route::Reader(reader);
                    }
                    Some(HomeEffect::Refresh(request)) => {
                        #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
                        if request.target == library::Refresh::Library && self.home.indexed.is_some() {
                            // Retry this request. A previously settled adjacent page remains selectable.
                            self.library_page = None;
                            self.home.finish_refresh(request, Load::Ready);
                            self.show_home();
                            return AppChanges::ALL;
                        }
                        self.home.finish_refresh(request, Load::Unavailable);
                        self.show_home();
                    }
                    #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
                    Some(effect @ HomeEffect::OpenIndexed(row)) => {
                        let input = scene.page_query.as_ref().and_then(|request| {
                            let (_, page) = self.home.indexed.as_ref()?.rows_for(request)?;
                            if !page.contains(row) { return None; }
                            self.editor.as_ref()?.0.select_indexed(self.displayed_library_read.as_ref()?, row)
                                .ok().flatten()
                        });
                        if let Some(row) = input {
                            self.route = open_picker(OpenRequest::Indexed(row)).unwrap_or_else(|| Route::needs_host(effect));
                        } else {
                            self.retire_indexed_read();
                            self.show_home();
                        }
                    }
                    Some(effect @ (HomeEffect::OpenPicker | HomeEffect::RepickRecent(_))) => {
                        let expected = match &effect {
                            HomeEffect::RepickRecent(target) => Some(target.uri().clone()),
                            _ => None,
                        };
                        self.route = open_picker(OpenRequest::Picker(expected)).unwrap_or_else(|| Route::needs_host(effect));
                    }
                    #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
                    Some(HomeEffect::OpenDrafts) => {
                        // Only this genuine Home action prepares the retained editor.
                        // The original initializer, not an activation or global lookup,
                        // must already have installed its weak owner and result wake.
                        self.route = match &self.editor {
                            Some((editor, wake)) => Route::ManagedEditor(managed_editor::Scene::open(editor, wake)),
                            None => Route::needs_host(HomeEffect::OpenDrafts),
                        };
                    }
                    #[cfg(all(feature = "managed-document-editor", any(target_os = "android", test)))]
                    Some(HomeEffect::DismissSearchKeyboard(_editor)) => {
                        // The menu is already open. A host with no managed field needs only a redraw.
                        #[cfg(target_os = "android")]
                        if let Some(field) = self.library_search.as_mut().filter(|f| f.action == _editor)
                            && field.dismiss_editing(managed_editor::DismissSearch::Menu).is_err() {
                            self.library_search = None;
                        }
                        self.show_home();
                    }
                    Some(HomeEffect::ClearResultField(editor)) => {
                        #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
                        if let Some(field) = self.library_search.as_ref().filter(|field| field.action == editor)
                            && !field.clear_without_focus().unwrap_or(false) {
                            self.library_search = None;
                        }
                        let _ = editor;
                        self.show_home();
                    }
                    Some(HomeEffect::StoreHiddenTypes(mask)) => {
                        #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
                        self.store_library_mask(mask, previous_mask);
                        let _ = mask;
                        self.show_home();
                    }
                    Some(effect) => self.route = Route::needs_host(effect),
                    None if self.home.owns(scene) => return AppChanges::NONE,
                    None => self.show_home(),
                },
                #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
                Route::ManagedEditor(scene) if !scene.is_ready() && action == BACK_TO_HOME => self.show_home(),
                Route::Reader(_) | Route::NeedsHost { .. } if action == BACK_TO_HOME => {
                    self.show_home();
                }
                #[cfg(all(target_os = "android", feature = "external-document-picker"))]
                Route::External(flow) if Some(action) == flow.home_action() => self.show_home(),
                #[cfg(all(target_os = "android", feature = "external-document-picker"))]
                Route::External(flow) if flow.failure().is_some_and(|f| f.chooses(action)) => {
                    // A new foreground selection, even if the failed open began from Recents.
                    self.route = open_picker(OpenRequest::Picker(None)).unwrap_or_else(|| Route::needs_host(HomeEffect::OpenPicker));
                }
                #[cfg(all(target_os = "android", feature = "external-pdf-page"))]
                Route::External(flow) => {
                    if !flow.navigate(action) { return AppChanges::NONE; }
                }
                #[cfg(all(target_os = "android", feature = "external-pdf-reader", not(feature = "external-pdf-page")))]
                Route::Pdf(page) if action == page.home => self.show_home(),
                Route::Reader(reader) => {
                    if !reader.activate(action) {
                        return AppChanges::NONE;
                    }
                }
                _ => return AppChanges::NONE,
            },
            AppEvent::Closed => {
                #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
                if self.editor.is_some() { self.library_filters = None; self.home.filter_status(library::FilterStatus::Loading); }
                self.home.clear_session_recents();
                self.configuration = None;
                self.host_direction = None;
                self.route = Route::Unmounted;
                return AppChanges::NONE;
            }
            _ => return AppChanges::NONE,
        }
        AppChanges::ALL
    }

    #[cfg(all(target_os = "android", feature = "external-document-picker"))]
    fn ready(&mut self) -> AppChanges {
        #[cfg(feature = "managed-document-editor")]
        if matches!(self.route, Route::Home(_)) {
            let search = self.take_search_text();
            let filters = self.take_library_filters();
            // Rebind before accepting any row result queued for a displaced filter.
            if filters || search { self.show_home(); }
            let changed = self.take_indexed_page();
            if changed { self.show_home(); }
            let drafts = self.ready_home_drafts();
            return if filters || search || changed { AppChanges::ALL } else { drafts };
        }
        #[cfg(feature = "managed-document-editor")]
        if let Route::ManagedEditor(scene) = &mut self.route {
            let progress = scene.ready(self.metrics, self.configuration);
            return self.apply_editor_progress(progress);
        }
        self.ready_external()
    }

    #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
    fn apply_editor_progress(&mut self, progress: managed_editor::Progress) -> AppChanges {
        match progress {
                managed_editor::Progress::None => AppChanges::NONE,
                managed_editor::Progress::Changed => AppChanges::ALL,
                managed_editor::Progress::Back => {
                    // Exact settled receipt, not a synthetic Back/activation or wake count.
                    self.show_home(); self.sync_home_drafts(); AppChanges::ALL
                }
                managed_editor::Progress::Incoming(transition) => transition.install(self),
        }
    }

    // The selected launcher is not switched until the exact returned service-init
    // patch bytes are reconciled. incoming_documents composes this actual mounted
    // editor receiver with Home; neither path invents a service activation.
    #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
    fn receive_editor_document(&mut self,
        event: native_ui::android::ResumedDocumentEvent<external_picker::resumed::Resources>) -> AppChanges {
        let Route::ManagedEditor(scene) = &mut self.route else { return AppChanges::NONE; };
        let progress = scene.receive_document(event, self.metrics, self.configuration);
        self.apply_editor_progress(progress)
    }

    #[cfg(all(target_os = "android", feature = "external-document-picker"))]
    fn ready_external(&mut self) -> AppChanges {
        #[cfg(feature = "managed-document-editor")]
        if !self.keep_home_input_current() { return AppChanges::ALL; }
        use external_picker::Progress;
        let (progress, success) = {
            let Route::External(flow) = &mut self.route else { return AppChanges::NONE };
            #[cfg(feature = "external-pdf-page")]
            let progress = {
                let bounds = self.metrics.bounds();
                #[cfg(feature = "external-pdf-zoom")]
                flow.zoom_geometry(bounds, zoom_scales(self.configuration));
                flow.ready_at(bounds.right, bounds.bottom, (density(self.configuration), font_scale(self.configuration)), pdf_system_dark(self.configuration))
            };
            #[cfg(not(feature = "external-pdf-page"))]
            let progress = flow.ready();
            (progress, flow.take_recent_success())
        };
        #[cfg(feature = "managed-document-editor")]
        if !self.finish_home_input(&progress, success.as_ref()) { return AppChanges::ALL; }
        if let Some(success) = success {
            self.remember_external(success);
        }
        match progress {
            Progress::None => AppChanges::NONE,
            Progress::Changed => AppChanges::ALL,
            Progress::PickerCancelled => {
                self.show_home();
                AppChanges::ALL
            }
            #[cfg(all(feature = "external-pdf-reader", not(feature = "external-pdf-page")))]
            Progress::Pdf(page) => {
                self.route = Route::Pdf(page);
                AppChanges::ALL
            }
            Progress::Open(reader) => {
                self.route = Route::Reader(reader);
                AppChanges::ALL
            }
        }
    }

    #[cfg(all(target_os = "android", feature = "external-document-picker"))]
    fn remember_external(&mut self, success: external_picker::RecentSuccess) {
        // The current Flow already validated the originating ticket; never store it.
        let external_picker::RecentSuccess { ticket: _origin, uri, display_name, kind } = success;
        let fallback = match kind {
            external_picker::RecentKind::SemanticReader => "Unnamed document",
            external_picker::RecentKind::OriginalPdfPage => "Unnamed PDF document",
        };
        self.home.record_session_open(uri, display_name, fallback);
    }

    fn shows_status(&self) -> bool {
        match &self.route {
            Route::NeedsHost { .. } => true,
            #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
            Route::ManagedEditor(scene) => !scene.is_ready(),
            #[cfg(all(target_os = "android", feature = "external-document-picker"))]
            Route::External(flow) => flow.shows_status(),
            _ => false,
        }
    }

    fn with_node<R>(
        &self,
        reader_palette: ReaderPalette<'_>,
        submit: impl FnOnce(&Node<'_>) -> R,
    ) -> Option<R> {
        let bounds = self.metrics.bounds();
        let (message, home, submit) = match &self.route {
            Route::Unmounted => return None,
            Route::Home(scene) => return Some(scene.with_node(submit)),
            Route::Reader(reader) => {
                return Some(reader.with_node(bounds.right, bounds.bottom, self.configuration, BACK_TO_HOME, reader_palette, submit));
            }
            #[cfg(all(target_os = "android", feature = "external-document-picker"))]
            Route::External(flow) => {
                #[cfg(feature = "external-pdf-page")]
                let submit = match flow.with_pdf(
                    bounds, density(self.configuration), font_scale(self.configuration), submit,
                ) {
                    Ok(result) => return Some(result),
                    Err(submit) => submit,
                };
                if let Some(failure) = flow.failure() {
                    return Some(failure.preview(
                        bounds, density(self.configuration), font_scale(self.configuration), self.home_direction(), submit,
                    ));
                }
                (flow.message(), flow.home_action()?, submit)
            }
            #[cfg(all(target_os = "android", feature = "external-pdf-reader", not(feature = "external-pdf-page")))]
            Route::Pdf(page) => {
                return Some(page.with_node(
                    bounds.right, bounds.bottom, density(self.configuration), reader_palette, submit,
                ));
            }
            #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
            Route::ManagedEditor(scene) => (scene.message(), BACK_TO_HOME, submit),
            Route::NeedsHost { effect, .. } => (match effect {
                HomeEffect::EditSearch { .. } => "Text entry requires a connected editor.",
                HomeEffect::OpenPicker | HomeEffect::RepickRecent(_) | HomeEffect::RequestAccess => {
                    "Opening files requires a connected document provider."
                }
                _ => "This action is unavailable in this reader.",
            }, BACK_TO_HOME, submit),
        };
        let (reason, back) = status_layout::StatusLayout::notice(bounds, density(self.configuration),
            font_scale(self.configuration), self.home_direction());
        let controls = [
            ui!(text(reason, None, message)),
            ui!(button(back, None, "Back to Home", home, true)),
        ];
        Some(submit(&ui!(frame(bounds, None, &controls))))
    }

    #[cfg(all(target_os = "android", feature = "external-document-picker"))]
    fn present_open_failure<E>(&self, submit: impl FnOnce(&Node<'_>) -> Option<Result<(), E>>)
        -> Option<Result<(), E>>
    {
        let Route::External(flow) = &self.route else { return None; };
        let failure = flow.failure()?;
        Some(failure.with_node(self.metrics.bounds(), density(self.configuration), font_scale(self.configuration),
            self.home_direction(), submit).unwrap_or(Ok(())))
    }

    #[cfg(all(target_os = "android", feature = "managed-document-editor"))]
    fn view_android(&self, frame: Frame<'_, native_ui::android::ActivityHost>)
        -> Result<(), native_ui::android::MountError> {
        if let (Route::Home(scene), Some(field)) = (&self.route, &self.library_search)
            && self.home.owns(scene) && let Some(bounds) = scene.search_bounds(field.action) {
            return scene.with_search_slot(field.action, |root| {
                let present = || {
                    self.present_scene(frame, root)?;
                    field.place(bounds)?;
                    Ok(())
                };
                #[cfg(feature = "external-pdf-zoom")]
                { self.zoom_gate.present_stock(root, present).unwrap_or(Ok(())) }
                #[cfg(not(feature = "external-pdf-zoom"))]
                { present() }
            });
        }
        if let Route::ManagedEditor(scene) = &self.route && scene.is_ready() {
            return scene.view(frame);
        }
        self.view(frame)
    }

    fn present_scene<H: AppHost>(&self, frame: Frame<'_, H>, root: &Node<'_>) -> Result<(), H::Error> {
        #[cfg(target_os = "android")]
        { frame.present_with_system_back(root, self.route_back_scope()) }
        #[cfg(not(target_os = "android"))]
        { frame.present(root) }
    }

    fn view<H: AppHost>(&self, frame: Frame<'_, H>) -> Result<(), H::Error> {
        #[cfg(all(target_os = "android", feature = "external-pdf-page"))]
        let recovery = match &self.route {
            Route::External(flow) => flow.begin_pdf_frame(),
            _ => None,
        };
        let present = |frame, root: &Node<'_>| {
            let result = self.present_scene(frame, root);
            #[cfg(all(target_os = "android", feature = "external-pdf-page"))]
            if result.is_ok() && let Some(confirm) = &recovery { confirm(root); }
            result
        };
        // System night mode is not proof of the mounted controls’ Material foreground.
        #[cfg(all(target_os = "android", feature = "external-document-picker"))]
        if matches!(&self.route, Route::External(flow) if flow.failure().is_some()) {
            return self.present_open_failure(|root| {
                #[cfg(feature = "external-pdf-zoom")]
                { self.zoom_gate.present_stock(root, || present(frame, root)) }
                #[cfg(not(feature = "external-pdf-zoom"))]
                { Some(present(frame, root)) }
            }).unwrap_or(Ok(()));
        }
        #[cfg(all(target_os = "android", feature = "external-pdf-zoom"))]
        {
            let mut frame = Some(frame);
            if let Route::External(flow) = &self.route && let Some(result) = flow.zoom_view(
                self.metrics.bounds(), density(self.configuration), font_scale(self.configuration),
                |root| present(frame.take().unwrap(), root),
            ) { return result; }
            // A replacement route also crosses the actual host boundary. None
            // from with_node is NOT an image-free presentation.
            return self.with_node(ReaderPalette::Inherit, |root| {
                self.zoom_gate.present_stock(root, || present(frame.take().unwrap(), root)).unwrap_or(Ok(()))
            }).unwrap_or(Ok(()));
        }
        #[cfg(not(all(target_os = "android", feature = "external-pdf-zoom")))]
        self.with_node(ReaderPalette::Inherit, |root| present(frame, root)).unwrap_or(Ok(()))
    }
}

// Exported data, not a JNI entry. Keeps a small packaging marker in the
// stripped cdylib so Gradle cannot silently pair it with a missing SAF jar.
#[cfg(all(target_os = "android", feature = "external-document-picker"))]
#[used]
#[unsafe(no_mangle)]
pub static ALLDOC_SAF_PACKAGING: [u8; b"\0alldoc.require.saf-document.v1\0".len()] =
    *b"\0alldoc.require.saf-document.v1\0";

// The PDF bridge is optional: its presence requires this capability, not vice versa.
#[cfg(all(target_os = "android", feature = "external-pdf-reader"))]
#[used]
#[unsafe(no_mangle)]
pub static ALLDOC_PDF_READER_CAPABILITY: [u8; b"\0alldoc.capability.pdf-reader.v1\0".len()] =
    *b"\0alldoc.capability.pdf-reader.v1\0";

// A metadata-only reader cannot run bitmap paging, even at the same app revision.
#[cfg(all(target_os = "android", feature = "external-pdf-page"))]
#[used]
#[unsafe(no_mangle)]
pub static ALLDOC_PDF_PAGE_CAPABILITY: [u8; b"\0alldoc.capability.pdf-page.v1\0".len()] =
    *b"\0alldoc.capability.pdf-page.v1\0";

// A Fit-only build uses the same PDF adapter, but has no regional zoom controls.
#[cfg(all(target_os = "android", feature = "external-pdf-zoom"))]
#[used]
#[unsafe(no_mangle)]
pub static ALLDOC_PDF_ZOOM_CAPABILITY: [u8; b"\0alldoc.capability.pdf-zoom.v1\0".len()] =
    *b"\0alldoc.capability.pdf-zoom.v1\0";

// Packaging must never silently activate the owned bridge without its Kotlin/producer inputs.
#[cfg(all(target_os = "android", feature = "external-pdf-owned-input"))]
#[used]
#[unsafe(no_mangle)]
pub static ALLDOC_OWNED_PDF_INPUT: [u8; b"\0alldoc.require.owned-pdf-input.v1\0".len()] =
    *b"\0alldoc.require.owned-pdf-input.v1\0";

// Even the owner-only stage needs the exact final Activity and managed inputs.
// Existing stock packaging rejects this marker; it is not a production feature cutover.
#[cfg(all(target_os = "android", feature = "managed-document-editor"))]
#[used]
#[unsafe(no_mangle)]
pub static ALLDOC_MANAGED_EDITOR_ACTIVITY: [u8; b"\0alldoc.require.document-activity.resumed.v1\0".len()] =
    *b"\0alldoc.require.document-activity.resumed.v1\0";

#[cfg(all(target_os = "android", feature = "external-document-picker"))]
fn start() -> Result<(), native_ui::android::LaunchError> {
    use native_ui::android::ActivityActivation;
    #[cfg(all(feature = "external-pdf-reader", not(feature = "external-pdf-owned-input"), not(feature = "managed-document-editor")))]
    type Services = smallthingz_native_ui::alldoc::AndroidReaderServices;
    #[cfg(all(not(feature = "external-pdf-reader"), not(feature = "managed-document-editor")))]
    type Services = smallthingz_native_ui::saf::DocumentPicker;
    #[cfg(all(feature = "external-pdf-owned-input", not(feature = "managed-document-editor")))]
    type Services = external_picker::pdf_owned_input::Services;
    #[cfg(feature = "managed-document-editor")]
    type Services = managed_editor::Services;
    let bind = Services::bind;
    let update = |shell: &mut Shell, event, activation: Option<ActivityActivation<'_, Services, _>>| {
            #[cfg(feature = "external-pdf-zoom")]
            let gate = std::rc::Rc::clone(&shell.zoom_gate);
            shell.reduce(event, |expected| match activation {
                Some(ActivityActivation::Service(Ok((service, wake)))) => {
                    let flow = match expected {
                        #[cfg(feature = "managed-document-editor")]
                        OpenRequest::Indexed(row) => external_picker::Flow::indexed(row, service.document_resources(), wake),
                        OpenRequest::Picker(expected) => {
                            // The wrapper owns only this registration's main-thread window.
                            // Picker/PDF still receive the original dependency and genuine activation.
                            #[cfg(feature = "managed-document-editor")]
                            let service = &service.stock;
                            #[cfg(feature = "external-pdf-owned-input")]
                            let producer = service.producer.clone();
                            #[cfg(feature = "external-pdf-owned-input")]
                            let service = &service.stock;
                            #[cfg(feature = "external-pdf-reader")]
                            let flow = external_picker::Flow::start(service.picker(), wake, service.pdf(),
                                #[cfg(feature = "external-pdf-owned-input")] producer, expected);
                            #[cfg(not(feature = "external-pdf-reader"))]
                            let flow = external_picker::Flow::start(service, wake, expected);
                            flow
                        }
                    };
                    #[cfg(feature = "external-pdf-zoom")]
                    let flow = {
                        let mut flow = flow;
                        flow.attach_zoom(gate, wake.clone());
                        flow
                    };
                    Some(Route::External(flow))
                }
                _ => None,
            })
        };
    #[cfg(feature = "managed-document-editor")]
    {
        native_ui::android::run_with_resumed_document_flows_and_service_init(
            Shell::default(), None, bind, Services::document_resources, true,
            |shell, service, wake| { shell.install_managed_editor(service, wake); },
            Shell::document_visit, Shell::receive_document, update, Shell::ready,
            Shell::view_android,
        )
    }
    #[cfg(not(feature = "managed-document-editor"))]
    {
        native_ui::android::run_with_service_observing_host_direction(
            Shell::default(), None, bind, update, Shell::ready, Shell::view,
        )
    }
}

#[cfg(all(target_os = "android", not(feature = "external-document-picker")))]
fn start() -> Result<(), native_ui::android::LaunchError> {
    native_ui::android::run_observing_host_direction(Shell::default(), Shell::update, Shell::view)
}

#[cfg(target_os = "android")]
native_ui::android_activity!(start);

/// Stock app bindings for the terminal host and its existing Home editor policy.
#[cfg(feature = "terminal")]
pub mod terminal_app {
    use super::*;
    use native_ui::dsl::TextFieldChange;

    /// The existing AllDoc routes, without Android picker or clipboard authority.
    pub struct TerminalApp(Shell, std::collections::VecDeque<Result<document::Document, document::OpenError>>, bool, Recovery);

    #[derive(Default)]
    struct Recovery {
        // Move the actual Reader, including its immutable text, format and page cache.
        // Neither a failed candidate nor Back reconstructs it from byte zero.
        previous: Option<reading_scene::Reader>,
        failure: Option<LocalFailure>,
        next_back: u32,
    }

    struct LocalFailure { message: &'static str, back: ActionId }

    impl Recovery {
        fn failed(&mut self, error: document::OpenError) {
            let message = match error {
                document::OpenError::Io(e) if e.kind() == std::io::ErrorKind::NotFound => "Document not found.",
                document::OpenError::Io(e) if e.kind() == std::io::ErrorKind::PermissionDenied => "Document access denied.",
                document::OpenError::Io(_) => "Unable to read this document.",
                document::OpenError::Parse(_) => "Invalid or unsupported document.",
            };
            // One four-ID range per bounded batch; never alias an old error's Back.
            self.failure = Some(LocalFailure { message, back: ActionId(self.next_back) });
            self.next_back += 1;
        }
    }

    impl Default for TerminalApp {
        fn default() -> Self {
            Self(Shell { home: Home::session(false), ..Shell::default() }, Default::default(), false, Recovery::default())
        }
    }

    impl TerminalApp {
        /// One startup preview; the source is an app-controlled regular file,
        /// never a provider URI or a concurrently replaced special-file path.
        #[cfg(target_os = "linux")]
        pub fn open_local(path: std::path::PathBuf) -> Result<Self, document::OpenError> {
            Self::open_locals(vec![path])
        }

        /// Decode a bounded, explicit local batch on one startup worker before
        /// raw mode. First Opened installs the first document; subsequent ones
        /// require Back and the current Home's genuine Open-a-document action.
        /// An initial failure enters no terminal. Later errors are retained until
        /// their explicit Home admission; Back restores the actual previous Reader.
        /// Close drops the pending batch, error and retained Reader without replay.
        /// No picker, permission, recents registration or live editor replacement.
        #[cfg(target_os = "linux")]
        pub fn open_locals(paths: Vec<std::path::PathBuf>) -> Result<Self, document::OpenError> {
            if paths.is_empty() || paths.len() > 4 {
                return Err(document::OpenError::Io(std::io::Error::new(
                    std::io::ErrorKind::InvalidInput, "Expected one to four local documents")));
            }
            use std::sync::atomic::{AtomicU32, Ordering};
            // Disjoint from Reader and Home actions. Reserve once before any I/O;
            // at most three later errors can be shown by this four-document batch.
            static NEXT_BACK: AtomicU32 = AtomicU32::new(0x3800_0000);
            let next_back = NEXT_BACK.fetch_update(Ordering::Relaxed, Ordering::Relaxed,
                |n| n.checked_add(4).filter(|next| *next < 0x3900_0000))
                .map_err(|_| document::OpenError::Io(std::io::Error::other("local action IDs exhausted")))?;
            let documents = local_documents::load(paths)?;
            let mut app = Self::default();
            app.0.home.set_local_open_available(documents.len() > 1);
            app.1 = documents;
            app.2 = true;
            app.3.next_back = next_back;
            Ok(app)
        }

        pub fn update(&mut self, event: AppEvent) -> AppChanges {
            if event == AppEvent::Closed {
                self.1.clear(); self.2 = false; self.3 = Recovery::default();
                self.0.home.set_local_open_available(false);
                return self.0.reduce(event, |_| None);
            }
            if let Some(failure) = &self.3.failure {
                return match event {
                    AppEvent::Action(action) if action == failure.back => {
                        self.3.failure = None;
                        if let Some(mut reader) = self.3.previous.take() {
                            reader.renew_pager();
                            self.0.route = Route::Reader(reader);
                        } else { self.0.show_home(); }
                        AppChanges::ALL
                    }
                    // Hidden Home, Reader and retired error actions cannot dismiss
                    // this failure, consume the next candidate or mutate the anchor.
                    AppEvent::Action(_) => AppChanges::NONE,
                    AppEvent::Opened(_) | AppEvent::Resized(_) | AppEvent::WindowConfiguration(_) => {
                        self.0.reduce(event, |_| None);
                        AppChanges::ALL
                    }
                    _ => AppChanges::NONE,
                };
            }
            let pending = &mut self.1;
            let mut failure = None;
            let changes = if matches!(event, AppEvent::Action(BACK_TO_HOME)) && matches!(self.0.route, Route::Reader(_)) {
                let Route::Reader(reader) = std::mem::replace(&mut self.0.route, Route::Unmounted) else { unreachable!() };
                self.3.previous = Some(reader);
                self.0.show_home();
                AppChanges::ALL
            } else {
                let changes = self.0.reduce(event, |expected| {
                    if !matches!(expected, OpenRequest::Picker(None)) { return None; } // no borrowed recent-file authority
                    match pending.pop_front()? {
                        Ok(doc) => Some(Route::Reader(reading_scene::Reader::from_external(doc))),
                        Err(error) => { failure = Some(error); None }
                    }
                });
                if matches!(self.0.route, Route::Reader(_)) { self.3.previous = None; }
                changes
            };
            if let Some(error) = failure { self.3.failed(error); }
            let opened = matches!(event, AppEvent::Opened(_)) && self.2;
            if opened {
                self.2 = false;
                if let Some(Ok(doc)) = self.1.pop_front() {
                    self.0.route = Route::Reader(reading_scene::Reader::from_external(doc));
                }
            }
            self.0.home.set_local_open_available(!self.1.is_empty());
            if opened { AppChanges::ALL } else { changes }
        }

        /// Only call with a borrowed change admitted by the current published field.
        pub fn committed(&mut self, change: TextFieldChange<'_>) -> AppChanges {
            if self.3.failure.is_some() { return AppChanges::NONE; }
            self.0.committed_home(change)
        }

        /// Stock terminal declaration: Home uses buttons, not editable fields.
        pub fn with_node<R>(&self, submit: impl FnOnce(&Node<'_>) -> R) -> Option<R> {
            if let Some(failure) = &self.3.failure {
                let bounds = self.0.metrics.bounds();
                let (reason, back) = status_layout::StatusLayout::notice(bounds, density(self.0.configuration),
                    font_scale(self.0.configuration), self.0.home_direction());
                let label = if self.3.previous.is_some() { "Back to document" } else { "Back to Home" };
                let controls = [
                    ui!(text(reason, None, failure.message)),
                    ui!(button(back, None, label, failure.back, true)),
                ];
                return Some(submit(&ui!(frame(bounds, None, &controls))));
            }
            #[cfg(target_os = "linux")]
            if let Route::Reader(reader) = &self.0.route {
                let bounds = self.0.metrics.bounds();
                return Some(reader.with_terminal_node(bounds.right, bounds.bottom,
                    self.0.configuration, BACK_TO_HOME, ReaderPalette::Inherit,
                    native_ui::terminal::TerminalMetrics::default(), submit));
            }
            self.0.with_node(ReaderPalette::Inherit, submit)
        }

        /// Editable Home for the line-editor runner; other routes keep their stock declarations.
        pub fn with_editable_node<R>(&self, submit: impl FnOnce(&Node<'_>) -> R) -> Option<R> {
            if self.3.failure.is_some() { return self.with_node(submit); }
            match &self.0.route {
                Route::Home(scene) => Some(scene.with_editable_node(submit)),
                _ => self.with_node(submit),
            }
        }
    }

    /// Runs the button-only Unix host for embedders without an editor policy.
    #[cfg(target_os = "linux")]
    pub fn run() -> Result<(), native_ui::terminal::TerminalHostError> {
        native_ui::terminal::run(TerminalApp::default(), TerminalApp::update, |app, frame| {
            app.with_node(|root| frame.present(root)).unwrap_or(Ok(()))
        })
    }

    /// The actual state used by the stock editor runner and embedded terminal hosts.
    /// Route/visit ownership stays here; this is not a second editor or document model.
    /// Deliver input synchronously through the current host publication.
    #[cfg(any(test, target_os = "linux"))]
    #[derive(Default)]
    pub struct EditorBinding {
        app: TerminalApp,
        active: Option<ActionId>,
        visit: u64,
    }

    #[cfg(any(test, target_os = "linux"))]
    impl From<TerminalApp> for EditorBinding {
        /// Use the stock committed-input binding for an already admitted app.
        fn from(app: TerminalApp) -> Self { Self { app, active: None, visit: 0 } }
    }

    #[cfg(any(test, target_os = "linux"))]
    impl EditorBinding {
        fn reconcile(&mut self) {
            let action = match &self.app.0.route {
                Route::Home(scene) if self.app.3.failure.is_none() && self.app.0.home.owns(scene) => scene.editor_action(),
                _ => None,
            };
            if self.active == action { return; }
            self.active = None;
            if let Some(action) = action && let Some(visit) = self.visit.checked_add(1) {
                self.visit = visit;
                self.active = Some(action);
            }
        }

        pub fn update(&mut self, event: AppEvent) -> AppChanges {
            let changes = self.app.update(event);
            self.reconcile(); // Closed also withdraws the field, despite returning NONE.
            changes
        }

        // Only called by the runner's synchronous, already-admitted edit delivery.
        pub fn committed(&mut self, change: TextFieldChange<'_>) -> AppChanges {
            if self.active != Some(change.action) { return AppChanges::NONE; }
            let changes = self.app.committed(change);
            self.reconcile();
            changes
        }

        /// Render the same published scene used by the stock Unix runner.
        #[cfg(target_os = "linux")]
        pub fn view<W: std::io::Write>(
            &self, frame: Frame<'_, native_ui::terminal::TerminalEditorHost<W>>,
        ) -> Result<(), native_ui::terminal::TerminalHostError> {
            self.with_node(|visit, root| match visit {
                Some(visit) => frame.present_terminal_editor(visit, root),
                None => frame.present(root),
            }).unwrap_or(Ok(()))
        }

        /// Only the current host's synchronous committed delivery may enter here.
        #[cfg(target_os = "linux")]
        pub fn edit(&mut self, edit: native_ui::terminal::TerminalEditEvent<'_>) -> AppChanges {
            match edit {
                native_ui::terminal::TerminalEditEvent::Change(change) => self.committed(change),
                native_ui::terminal::TerminalEditEvent::Submit(_) => AppChanges::NONE,
            }
        }

        pub fn with_node<R>(&self, submit: impl FnOnce(Option<u64>, &Node<'_>) -> R) -> Option<R> {
            match self.active {
                Some(_) => self.app.with_editable_node(|root| submit(Some(self.visit), root)),
                None => self.app.with_node(|root| submit(None, root)),
            }
        }
    }

    /// Runs the same terminal routes with an editor policy supplied by the caller.
    /// The stock Linux launcher supplies TerminalLineEditor here; run() remains
    /// the explicit button-only path for embedders.
    #[cfg(target_os = "linux")]
    pub fn run_with_editor<E: native_ui::terminal::TerminalEditorOwner>(
        editor: E,
    ) -> Result<(), native_ui::terminal::TerminalHostError> {
        run_app_with_editor(TerminalApp::default(), editor)
    }

    /// Same stock runner, with a one-shot local preview admitted before startup.
    #[cfg(target_os = "linux")]
    pub fn run_app_with_editor<E: native_ui::terminal::TerminalEditorOwner>(
        app: TerminalApp, editor: E,
    ) -> Result<(), native_ui::terminal::TerminalHostError> {
        use native_ui::terminal::{TerminalMetrics, TerminalTheme};
        native_ui::terminal::run_with_editor(
            TerminalMetrics::default(), TerminalTheme::default(),
            EditorBinding::from(app),
            EditorBinding::update,
            EditorBinding::view,
            editor,
            EditorBinding::edit,
        )
    }

    #[cfg(test)]
    mod tests {
        use super::*;
        use native_ui::dsl::Content;

        fn press(app: &mut TerminalApp, label: &str) {
            let (_, id) = app.0.with_node(ReaderPalette::Inherit, |root| {
                library::test_home_button(root, label)
            }).flatten().expect(label);
            assert!(!app.update(AppEvent::Action(id)).is_empty());
        }

        fn editor(app: &TerminalApp, value: &str) -> ActionId {
            fn field<'a>(node: &Node<'a>) -> Option<(ActionId, &'a str)> {
                match node.content {
                    Content::TextField { field } => Some((field.action, field.field.value)),
                    Content::Frame { children } => children.iter().find_map(field),
                    _ => None,
                }
            }
            app.with_editable_node(|root| {
                let (action, actual) = field(root).expect("current Library editor");
                assert_eq!(actual, value);
                action
            }).unwrap()
        }

        #[test]
        fn borrowed_edit_uses_current_home_and_does_not_change_the_stock_projection() {
            let mut app = TerminalApp::default();
            app.update(AppEvent::Opened(WindowMetrics::new(480, 720)));
            press(&mut app, "Library");
            let action = editor(&app, "");
            let value = String::from("Report 12");
            let change = TextFieldChange { action, value: &value };
            assert!(!app.committed(change).is_empty());
            assert_eq!(editor(&app, &value), action);
            assert!(app.committed(change).is_empty());

            press(&mut app, "Settings");
            assert!(app.committed(TextFieldChange { action, value: "not Home" }).is_empty());
            press(&mut app, "Back to Home");
            assert_eq!(editor(&app, &value), action);
            press(&mut app, "Recents");
            press(&mut app, "Library");
            assert_ne!(editor(&app, &value), action);
            assert!(app.committed(TextFieldChange { action, value: "retired editor" }).is_empty());

            // The stock TTY path still uses the ordinary button declaration.
            press(&mut app, "Find: Report 12");
            assert!(matches!(&app.0.route, Route::NeedsHost { effect: HomeEffect::EditSearch { .. }, .. }));
        }

        #[test]
        fn editor_visits_follow_live_search_without_reusing_a_returned_action() {
            fn button(state: &EditorBinding, label: &str) -> ActionId {
                state.with_node(|_, root| library::test_home_button(root, label))
                    .flatten().expect(label).1
            }
            fn press(state: &mut EditorBinding, label: &str) {
                let action = button(state, label);
                assert!(!state.update(AppEvent::Action(action)).is_empty());
            }
            fn field<'a>(node: &Node<'a>) -> Option<(ActionId, &'a str)> {
                match node.content {
                    Content::TextField { field } => Some((field.action, field.field.value)),
                    Content::Frame { children } => children.iter().find_map(field),
                    _ => None,
                }
            }
            fn visible(state: &EditorBinding) -> Option<(u64, ActionId, String)> {
                state.with_node(|visit, root| match (visit, field(root)) {
                    (Some(visit), Some((action, value))) => Some((visit, action, value.to_owned())),
                    (None, None) => None,
                    _ => panic!("visit and declaration disagree"),
                }).flatten()
            }

            let mut state = EditorBinding::default();
            let opened = AppEvent::Opened(WindowMetrics::new(480, 720));
            state.update(opened);
            assert_eq!(visible(&state), None);
            press(&mut state, "Library");
            let (visit, action, old_value) = visible(&state).unwrap();
            assert!(old_value.is_empty());

            let canonical = "x".repeat(127);
            let draft = format!("{canonical}🚀");
            let edit = TextFieldChange { action, value: &draft };
            assert!(!state.committed(edit).is_empty());
            assert!(!state.committed(edit).is_empty()); // raw overflow must repaint the canonical field
            assert!(state.committed(TextFieldChange { action, value: &canonical }).is_empty());
            state.update(AppEvent::Resized(WindowMetrics::new(480, 640)));
            press(&mut state, "Library (selected)");
            assert_eq!(visible(&state), Some((visit, action, canonical.clone())));

            press(&mut state, "Settings");
            assert!(matches!(&state.app.0.route, Route::NeedsHost { effect: HomeEffect::Settings, .. }));
            assert_eq!(visible(&state), None);
            assert!(state.committed(TextFieldChange { action, value: "departed" }).is_empty());
            press(&mut state, "Back to Home");
            let (returned, same_action, value) = visible(&state).unwrap();
            assert!(returned > visit);
            assert_eq!((same_action, value), (action, canonical));
            press(&mut state, "Recents");
            assert_eq!(visible(&state), None);
            press(&mut state, "Library");
            let (reselected, different, _) = visible(&state).unwrap();
            assert!(reselected > returned);
            assert_ne!(different, action);
            assert!(state.committed(TextFieldChange { action, value: "retired" }).is_empty());
            assert!(state.update(AppEvent::Closed).is_empty());
            assert_eq!(state.active, None);
            assert_eq!(visible(&state), None);
            state.update(opened);
            let (reopened, same_action, _) = visible(&state).unwrap();
            assert_eq!(same_action, different);
            assert!(reopened > reselected);

            let mut exhausted = EditorBinding { visit: u64::MAX - 1, ..EditorBinding::default() };
            exhausted.update(opened);
            press(&mut exhausted, "Library");
            let (last, old_action, _) = visible(&exhausted).unwrap();
            assert_eq!(last, u64::MAX);
            press(&mut exhausted, "Settings");
            press(&mut exhausted, "Back to Home");
            assert_eq!(editor(&exhausted.app, ""), old_action); // same logical Home field
            assert_eq!(visible(&exhausted), None); // do not reissue the spent visit
            assert!(exhausted.committed(TextFieldChange { action: old_action, value: "late" }).is_empty());
            let _ = button(&exhausted, "Find documents"); // stock fallback remains usable
            press(&mut exhausted, "Recents");
            press(&mut exhausted, "Library");
            assert_eq!(visible(&exhausted), None);
        }

        #[test]
        fn normalized_noop_republishes_the_same_home_field_without_rotating_its_visit() {
            let mut state = EditorBinding::default();
            state.update(AppEvent::Opened(WindowMetrics::new(480, 720)));
            let library = state.with_node(|_, root| library::test_home_button(root, "Library"))
                .flatten().unwrap().1;
            state.update(AppEvent::Action(library));
            let action = editor(&state.app, "");
            let canonical = "界".repeat(126) + "🚀"; // exactly 128 UTF-16 units
            assert!(!state.committed(TextFieldChange { action, value: &canonical }).is_empty());
            let visit = state.visit;
            let before = state.with_node(|_, root| library::test_home_button(root, "Settings"))
                .flatten().unwrap().1;
            // CR/LF removal and a supplementary scalar beyond the limit both
            // leave the query unchanged, but must refresh the editor declaration.
            for raw in [format!("\r{canonical}\n"), format!("{canonical}more")] {
                assert!(!state.committed(TextFieldChange { action, value: &raw }).is_empty());
                assert_eq!(state.visit, visit);
                assert_eq!(editor(&state.app, &canonical), action);
                let Route::Home(scene) = &state.app.0.route else { panic!("departed Home") };
                assert!(state.app.0.home.owns(scene));
                let settings = state.with_node(|_, root| library::test_home_button(root, "Settings"))
                    .flatten().unwrap().1;
                assert_eq!(settings, before); // no fresh Home action range was allocated
            }
            assert!(state.committed(TextFieldChange { action, value: &canonical }).is_empty());
            state.update(AppEvent::Resized(WindowMetrics::new(480, 640)));
            assert_eq!(state.visit, visit);
            let recents = state.with_node(|_, root| library::test_home_button(root, "Recents"))
                .flatten().unwrap().1;
            state.update(AppEvent::Action(recents));
            assert!(state.committed(TextFieldChange { action, value: "retired" }).is_empty());
            state.update(AppEvent::Closed);
            assert!(state.committed(TextFieldChange { action, value: "after close" }).is_empty());
            assert_eq!(state.active, None);
        }

        #[cfg(target_os = "linux")]
        #[test]
        fn mounted_home_republishes_a_normalized_committed_draft_without_changing_keyboard_binding() {
            use native_ui::terminal::{TerminalInput, TerminalInteraction, TerminalMetrics, TerminalSurface, TerminalTheme};
            fn deliver<'a>(
                state: &EditorBinding, raw: &'a str, surface: &mut TerminalSurface,
                input: &mut TerminalInteraction, decoder: &mut TerminalInput, output: &mut Vec<u8>,
            ) -> TextFieldChange<'a> {
                state.with_node(|visit, root| {
                    assert_eq!(visit, Some(state.visit));
                    let mut scene = surface.present_committed_field_scene(input, root, output).unwrap();
                    if let Some(change) = scene.committed(raw) { return change; }
                    for _ in 0..16 {
                        decoder.feed(b"\t", |event| assert!(scene.handle(event).unwrap().is_none()));
                        if let Some(change) = scene.committed(raw) { return change; }
                    }
                    panic!("Tab did not reach the existing Home field");
                }).unwrap()
            }

            let mut state = EditorBinding::default();
            state.update(AppEvent::Opened(WindowMetrics::new(480, 720)));
            let library = state.with_node(|_, root| library::test_home_button(root, "Library"))
                .flatten().unwrap().1;
            state.update(AppEvent::Action(library));
            let mut surface = TerminalSurface::new(60, 45, TerminalMetrics::default(), TerminalTheme::default()).unwrap();
            let mut input = TerminalInteraction::new();
            let mut decoder = TerminalInput::new(false);
            let mut output = Vec::new();
            let canonical = "界".repeat(126) + "🚀";
            // This boundary accepts a settled single-line draft, not wire paste.
            // The stock terminal decoder deliberately discards bracketed paste.
            let raw = format!("{canonical}extra");
            let first = deliver(&state, &raw, &mut surface, &mut input, &mut decoder, &mut output);
            let action = first.action;
            assert!(!state.committed(first).is_empty());
            assert_eq!(editor(&state.app, &canonical), action);
            let visit = state.visit;
            let before = state.with_node(|_, root| library::test_home_button(root, "Settings"))
                .flatten().unwrap().1;
            let again = deliver(&state, &raw, &mut surface, &mut input, &mut decoder, &mut output);
            assert_eq!(again.action, action);
            assert!(!state.committed(again).is_empty()); // requests canonical repaint despite unchanged query
            assert_eq!(state.visit, visit);
            assert_eq!(editor(&state.app, &canonical), action);
            assert_eq!(state.with_node(|_, root| library::test_home_button(root, "Settings"))
                .flatten().unwrap().1, before);
            state.with_node(|_, root| {
                let mut scene = surface.present_committed_field_scene(&mut input, root, &mut output).unwrap();
                assert!(scene.focused_editor().is_some());
                // Equal and multiline proposals produce no event at the real host
                // boundary; do not manufacture a reducer call or Tab until one exists.
                assert!(scene.committed(&canonical).is_none());
                assert!(scene.committed(&format!("\r{canonical}\nextra")).is_none());
            }).unwrap();
            assert!(!output.is_empty());
        }

        // Only for a source view rebound to NativeViews' committed-field owner
        // (ccaa43b0 or exact equivalent), never on the stock 54ec terminal.
        #[cfg(target_os = "linux")]
        #[test]
        fn real_mounted_field_delivers_one_borrowed_library_change() {
            use native_ui::terminal::{TerminalInput, TerminalInteraction, TerminalMetrics, TerminalSurface, TerminalTheme};

            let mut app = TerminalApp::default();
            app.update(AppEvent::Opened(WindowMetrics::new(480, 720)));
            press(&mut app, "Library");
            let action = editor(&app, "");
            let draft = String::from("Edited through committed field");
            let mut surface = TerminalSurface::new(60, 45, TerminalMetrics::default(), TerminalTheme::default()).unwrap();
            let mut input = TerminalInteraction::new();
            let mut decoder = TerminalInput::new(false);
            let mut output = Vec::new();
            let change = app.with_editable_node(|root| {
                let mut scene = surface.present_committed_field_scene(&mut input, root, &mut output).unwrap();
                assert!(scene.committed(&draft).is_none()); // no focused field yet
                for _ in 0..16 {
                    decoder.feed(b"\t", |event| assert!(scene.handle(event).unwrap().is_none()));
                    if let Some(change) = scene.committed(&draft) {
                        assert!(scene.committed("second delivery").is_none());
                        return change;
                    }
                }
                panic!("Tab did not reach the live Library field");
            }).unwrap(); // release the field scene and tree before mutating the model
            assert_eq!((change.action, change.value), (action, draft.as_str()));
            assert!(!app.committed(change).is_empty());
            assert_eq!(editor(&app, &draft), action);
            assert!(!output.is_empty());
        }
    }
}


#[cfg(test)]
mod tests {
    use super::*;
    use native_ui::dsl::Content;

    fn button(root: &Node<'_>, name: &str) -> Option<ActionId> {
        match root.content {
            Content::Button { label, action, enabled: true, .. } if label == name => Some(action),
            Content::Frame { children } => children.iter().find_map(|child| button(child, name)),
            _ => None,
        }
    }

    fn click(shell: &mut Shell, label: &str) {
        let action = shell.with_node(ReaderPalette::Inherit, |root| button(root, label)).flatten().expect(label);
        assert!(!shell.update(AppEvent::Action(action)).is_empty());
    }

    fn contains(root: &Node<'_>, expected: &str) -> bool {
        match root.content {
            Content::Text { text } => text == expected,
            #[cfg(target_os = "android")]
            Content::SelectableText { field, .. } => field.field.value == expected,
            Content::Frame { children } => children.iter().any(|child| contains(child, expected)),
            _ => false,
        }
    }

    #[test]
    fn reader_palette_changes_only_the_root_fill_when_the_host_matches() {
        let mut shell = Shell::default();
        shell.update(AppEvent::Opened(WindowMetrics::new(360, 640)));
        click(&mut shell, "Open Office guide example");
        let appearance = appearance::AppAppearance::default();
        let unneeded_resource = |_| -> Result<u32, ()> { Err(()) };
        let day = appearance.resolve(false, 30, unneeded_resource);
        let night = appearance.resolve(true, 30, unneeded_resource);
        assert_ne!(day.theme.background, night.theme.background);
        let scene = |palette| shell.with_node(palette, |root| {
            assert!(contains(root, "AllDoc field guide"));
            assert_eq!(button(root, "Back to Home"), Some(BACK_TO_HOME));
            let next = button(root, "Next text").expect("enabled text pager");
            (root.bounds, root.background, next)
        }).expect("reader scene");
        let (bounds, inherited, next) = scene(ReaderPalette::Inherit);
        assert_eq!(inherited, None);
        assert_eq!(scene(ReaderPalette::HostMatched(&day.theme)), (bounds, Some(day.theme.background), next));
        assert_eq!(scene(ReaderPalette::HostMatched(&night.theme)), (bounds, Some(night.theme.background), next));
    }

    fn visible_action(shell: &Shell, label: &str) -> ActionId {
        shell.with_node(ReaderPalette::Inherit, |node| button(node, label)).flatten().expect(label)
    }

    #[test]
    fn retired_text_pager_cannot_turn_the_reopened_example() {
        let mut shell = Shell::default();
        shell.update(AppEvent::Opened(WindowMetrics::new(360, 640)));
        click(&mut shell, "Open Office guide example");
        let old_next = visible_action(&shell, "Next text");
        click(&mut shell, "Next text");
        let old_previous = visible_action(&shell, "Previous text");
        click(&mut shell, "Back to Home");
        click(&mut shell, "Open Office guide example");
        let next = visible_action(&shell, "Next text");
        shell.update(AppEvent::Resized(WindowMetrics::new(380, 680)));
        assert_eq!(visible_action(&shell, "Next text"), next);
        assert!(shell.update(AppEvent::Action(old_next)).is_empty(), "retired Next moved the replacement");
        assert!(shell.with_node(ReaderPalette::Inherit, |root| contains(root, "AllDoc field guide")).unwrap());
        click(&mut shell, "Next text");
        assert!(shell.update(AppEvent::Action(old_previous)).is_empty());
        click(&mut shell, "Previous text");
        assert!(shell.with_node(ReaderPalette::Inherit, |root| contains(root, "AllDoc field guide")).unwrap());
    }

    #[test]
    fn retired_sheet_pager_cannot_switch_the_reopened_worksheet() {
        let reader = || reading_scene::Reader::from_picked(document::read_external(
            include_bytes!("../../documents/fixtures/repeated-cells.ods").as_slice(), &mut || false).unwrap());
        let mut shell = Shell::default();
        shell.update(AppEvent::Opened(WindowMetrics::new(360, 640)));
        shell.route = Route::Reader(reader());
        let old_next = visible_action(&shell, "Next sheet");
        click(&mut shell, "Next sheet");
        let old_previous = visible_action(&shell, "Previous sheet");
        click(&mut shell, "Back to Home");
        shell.route = Route::Reader(reader());
        assert!(shell.update(AppEvent::Action(old_next)).is_empty(), "retired Next sheet moved the replacement");
        click(&mut shell, "Next sheet");
        assert!(shell.update(AppEvent::Action(old_previous)).is_empty());
        click(&mut shell, "Previous sheet");
        assert!(shell.with_node(ReaderPalette::Inherit, |root| contains(root, "Value")).unwrap());
    }

    #[test]
    fn visible_home_action_opens_real_rtf_and_keeps_paragraph_on_rotation() {
        let mut shell = Shell::default();
        shell.update(AppEvent::Opened(WindowMetrics::new(1080, 1920)));
        click(&mut shell, "Open Office guide example");
        assert_eq!(shell.with_node(ReaderPalette::Inherit, |root| contains(root, "AllDoc field guide")), Some(true));
        click(&mut shell, "Next text");
        shell.update(AppEvent::Resized(WindowMetrics::new(1920, 1080)));
        assert_eq!(shell.with_node(ReaderPalette::Inherit, |root| (root.bounds, contains(root,
            "Normal view scrolls vertically.\nPresent view shows one page at a time.\nSecond page\nKeep a notebook close and a reading list short."))),
                   Some((IRect::new(0, 0, 1920, 1080), true)));
        click(&mut shell, "Back to Home");
        click(&mut shell, "Open Office guide example");
        assert_eq!(shell.with_node(ReaderPalette::Inherit, |root| contains(root, "AllDoc field guide")), Some(true));
        shell.update(AppEvent::Closed);
        assert!(shell.with_node(ReaderPalette::Inherit, |_| ()).is_none());
    }

    #[test]
    fn stale_action_keeps_the_current_visible_buttons_valid() {
        let mut shell = Shell::default();
        shell.update(AppEvent::Opened(WindowMetrics::new(360, 640)));
        let guide = "Open Office guide example";
        let old = shell.with_node(ReaderPalette::Inherit, |root| button(root, guide)).flatten().unwrap();
        shell.update(AppEvent::Resized(WindowMetrics::new(640, 360)));
        let current = shell.with_node(ReaderPalette::Inherit, |root| button(root, guide)).flatten().unwrap();
        assert_ne!(old, current);
        for stale in [old, BACK_TO_HOME] {
            assert!(shell.update(AppEvent::Action(stale)).is_empty());
            assert_eq!(shell.with_node(ReaderPalette::Inherit, |root| button(root, guide)).flatten(), Some(current));
        }
        assert!(!shell.update(AppEvent::Action(current)).is_empty());
        assert_eq!(shell.with_node(ReaderPalette::Inherit, |root| contains(root, "AllDoc field guide")), Some(true));
    }

    fn shell_with_picker() -> Shell {
        Shell { home: Home::session(true), ..Shell::default() }
    }

    #[cfg(target_os = "android")]
    #[test]
    fn only_the_displayed_internal_reader_visit_accepts_system_back() {
        let mut shell = Shell::default();
        shell.update(AppEvent::Opened(WindowMetrics::new(360, 640)));
        click(&mut shell, "Open Office guide example");
        let first = shell.route_back_scope().unwrap();
        click(&mut shell, "Next text");
        shell.update(AppEvent::Resized(WindowMetrics::new(640, 360)));
        assert_eq!(shell.route_back_scope(), Some(first));
        assert!(!shell.update(AppEvent::SystemBackCommitted(first)).is_empty());
        assert!(shell.route_back_scope().is_none());
        click(&mut shell, "Open Office guide example");
        let second = shell.route_back_scope().unwrap();
        assert_ne!(second, first);
        assert!(shell.update(AppEvent::SystemBackCommitted(first)).is_empty());
        assert_eq!(shell.route_back_scope(), Some(second));
        assert!(!shell.update(AppEvent::SystemBackCommitted(second)).is_empty());
        assert!(matches!(shell.route, Route::Home(_)));
    }

    #[cfg(target_os = "android")]
    #[test]
    fn committed_back_dismisses_only_the_menu_that_published_it() {
        let mut shell = shell_with_picker();
        shell.update(AppEvent::Opened(WindowMetrics::new(520, 700)));
        click(&mut shell, "Library");
        click(&mut shell, "Filter documents");
        let filters = shell.route_back_scope().unwrap();
        click(&mut shell, "Sort documents · Recently modified");
        let sort = shell.route_back_scope().unwrap();
        assert_ne!(filters, sort);
        assert!(shell.update(AppEvent::SystemBackCommitted(filters)).is_empty());
        assert_eq!(shell.route_back_scope(), Some(sort));
        assert!(!shell.update(AppEvent::SystemBackCommitted(sort)).is_empty());
        assert!(matches!(&shell.route, Route::Home(scene) if shell.home.owns(scene)));
        assert!(shell.route_back_scope().is_none());
        assert!(shell.update(AppEvent::SystemBackCommitted(sort)).is_empty());
    }

    #[test]
    fn unavailable_screen_back_is_stable_on_redraw_and_scoped_to_one_visit() {
        let mut shell = shell_with_picker();
        shell.update(AppEvent::Opened(WindowMetrics::new(360, 640)));
        click(&mut shell, "Library");
        shell.home.reduce(library::HomeAction::SetQuery("report".into()));
        shell.show_home();
        click(&mut shell, "Settings");
        let first = shell.back_owner().expect("the displayed fallback must own Back");
        shell.update(AppEvent::Resized(WindowMetrics::new(640, 360)));
        assert_eq!(shell.back_owner(), Some(first));
        assert!(!shell.commit_back(first).is_empty());
        assert!(shell.back_owner().is_none());
        assert!(shell.with_node(ReaderPalette::Inherit, |n| button(n, "Clear search")).flatten().is_some());

        click(&mut shell, "Settings");
        let second = shell.back_owner().unwrap();
        assert_ne!(first, second);
        assert!(shell.commit_back(first).is_empty());
        assert_eq!(shell.back_owner(), Some(second));
        click(&mut shell, "Back to Home");
        click(&mut shell, "Filter documents");
        let menu = shell.back_owner().unwrap();
        assert_ne!(menu, second);
        assert!(shell.commit_back(second).is_empty());
        assert_eq!(shell.back_owner(), Some(menu));
        assert!(!shell.commit_back(menu).is_empty());
        assert!(shell.back_owner().is_none());
    }

    #[test]
    fn unavailable_picker_retains_request_and_returns_to_selected_library_tab() {
        let mut shell = shell_with_picker();
        shell.update(AppEvent::Opened(WindowMetrics::new(360, 640)));
        click(&mut shell, "Library");
        click(&mut shell, "Open a document");
        assert!(matches!(shell.route, Route::NeedsHost { effect: HomeEffect::OpenPicker, .. }));
        click(&mut shell, "Back to Home");
        assert!(shell.with_node(ReaderPalette::Inherit, |root| button(root, "Library (selected)")).flatten().is_some());
    }

    #[test]
    fn only_a_current_home_picker_action_consumes_the_launcher() {
        let mut shell = shell_with_picker();
        let unexpected = |_| panic!("unexpected picker launch");
        shell.reduce(AppEvent::Opened(WindowMetrics::new(360, 640)), unexpected);
        click(&mut shell, "Library");
        let picker = |shell: &Shell| shell.with_node(ReaderPalette::Inherit, |n| button(n, "Open a document")).flatten().unwrap();
        let stale = picker(&shell);
        shell.reduce(AppEvent::Resized(WindowMetrics::new(640, 360)), unexpected);
        let current = picker(&shell);
        assert_ne!(current, stale);
        assert!(shell.reduce(AppEvent::Action(stale), unexpected).is_empty());

        let mut launches = 0;
        shell.reduce(AppEvent::Action(current), |expected| {
            assert!(matches!(expected, OpenRequest::Picker(None)));
            launches += 1;
            None
        });
        assert_eq!(launches, 1);
        assert!(matches!(shell.route, Route::NeedsHost { effect: HomeEffect::OpenPicker, .. }));
        assert!(shell.reduce(AppEvent::Action(current), unexpected).is_empty());
        shell.reduce(AppEvent::Action(BACK_TO_HOME), unexpected);
        assert!(shell.with_node(ReaderPalette::Inherit, |n| button(n, "Library (selected)")).flatten().is_some());
        shell.reduce(AppEvent::Closed, unexpected);
    }

    #[cfg(all(target_os = "android", feature = "external-document-picker"))]
    #[test]
    fn service_ready_ignores_routes_without_a_pending_owner() {
        let mut shell = Shell::default();
        assert!(shell.ready().is_empty());
        shell.update(AppEvent::Opened(WindowMetrics::new(360, 640)));
        assert!(shell.ready().is_empty());
        click(&mut shell, "Open Office guide example");
        assert!(shell.ready().is_empty());
        shell.update(AppEvent::Closed);
        assert!(shell.ready().is_empty());
    }

    #[test]
    fn cold_home_reports_empty_session_and_unavailable_catalogs_without_retry() {
        let mut shell = shell_with_picker();
        shell.update(AppEvent::Opened(WindowMetrics::new(360, 800)));
        let check = |shell: &Shell, message, retry| {
            shell.with_node(ReaderPalette::Inherit, |root| {
                assert!(contains(root, message));
                assert!(button(root, retry).is_none());
                assert!(button(root, "Open a document").is_some());
            }).unwrap();
        };
        check(&shell, "No documents opened this session.", "Retry recent documents");
        click(&mut shell, "Library");
        check(&shell, "Library browsing is unavailable.", "Retry library results");
        click(&mut shell, "Folders");
        check(&shell, "Folder browsing is unavailable.", "Retry locations");

        let mut shell = Shell { home: Home::session(false), ..Shell::default() };
        shell.update(AppEvent::Opened(WindowMetrics::new(360, 800)));
        shell.with_node(ReaderPalette::Inherit, |root| {
            assert!(contains(root, "Document picking is unavailable."));
            assert!(button(root, "Open a document").is_none());
        }).unwrap();
    }

    #[test]
    fn recent_scene_requests_only_its_exact_target_and_clears_on_close() {
        let mut shell = shell_with_picker();
        let size = WindowMetrics::new(360, 800);
        let uri = ContentUri::parse("content://opaque/document/a%2Fb").unwrap();
        let repick = |shell: &Shell| shell.with_node(ReaderPalette::Inherit, |root|
            button(root, "Recent 1 · Select again: Notes.rtf")).flatten();
        shell.home.record_session_open(uri.clone(), Some("Notes.rtf".into()), "Unnamed document");
        shell.update(AppEvent::Opened(size));
        let stale = repick(&shell).unwrap();
        shell.update(AppEvent::Resized(WindowMetrics::new(800, 360)));
        let current = repick(&shell).unwrap();
        assert_ne!(stale, current);
        let unexpected = |_| panic!("stale action must not launch any picker");
        assert!(shell.reduce(AppEvent::Action(stale), unexpected).is_empty());
        shell.reduce(AppEvent::Action(current), |expected| {
            assert!(matches!(expected, OpenRequest::Picker(Some(target)) if target == uri));
            None // provider is not attached
        });
        assert!(matches!(shell.route, Route::NeedsHost { effect: HomeEffect::RepickRecent(_), .. }));
        click(&mut shell, "Back to Home");
        let before_close = repick(&shell).expect("unavailable launch did not change history");
        shell.update(AppEvent::Closed);
        shell.update(AppEvent::Opened(size));
        assert!(repick(&shell).is_none());
        assert!(shell.reduce(AppEvent::Action(before_close), unexpected).is_empty());
    }

    #[cfg(all(target_os = "android", feature = "external-pdf-zoom"))]
    #[test]
    fn zoom_controls_invalidate_on_unit_sample_withdrawal_and_return() {
        let unit = WindowConfiguration::new(1.0, 1.0, Some(false));
        let night = WindowConfiguration::new(1.0, 1.0, Some(true));
        let mut geometry = Vec::new();
        for (previous, next, redraw) in [
            (None, unit, true), (unit, night, false), (night, None, true),
            (None, None, false), (None, unit, true),
        ] {
            let changes = update_zoom_controls(previous, next, |scales| geometry.push(scales));
            assert_eq!(!changes.is_empty(), redraw);
        }
        assert_eq!(geometry, [Some((1.0, 1.0)), None, Some((1.0, 1.0))]);
    }

    fn home_target(shell: &Shell, label: &str) -> Option<(IRect, ActionId)> {
        shell.with_node(ReaderPalette::Inherit, |root| library::test_home_button(root, label)).flatten()
    }

    #[test]
    fn observed_host_direction_reflows_home_at_the_same_size() {
        use LayoutDirection::{LeftToRight, RightToLeft};
        let mut shell = shell_with_picker();
        for i in 1..=11 {
            let uri = ContentUri::parse(&format!("content://test/document/{i}")).unwrap();
            shell.home.record_session_open(uri, Some(format!("File {i}")), "Unnamed");
        }
        let viewport = WindowMetrics::new(479, 720); // dock width 451 after 14px margins
        let config = WindowConfiguration::new(1.0, 1.0, Some(false));
        let find = |shell: &Shell, label| home_target(shell, label).expect(label);

        // Delivery without an open host must not seed a new window.
        assert!(shell.update(AppEvent::HostLayoutDirection(Some(RightToLeft))).is_empty());
        shell.update(AppEvent::Opened(viewport));
        shell.update(AppEvent::WindowConfiguration(config));
        assert_eq!(shell.host_direction, None);
        let (left, old) = find(&shell, "Recents (selected)");
        assert_eq!((left.left, left.right), (14, 162));
        let next = find(&shell, "Next results").0;
        assert_eq!((next.left, next.right), (239, 467));
        assert!(home_target(&shell, "Previous results").is_none());

        assert!(!shell.update(AppEvent::HostLayoutDirection(Some(RightToLeft))).is_empty());
        assert_eq!(shell.metrics, viewport);
        assert_eq!(shell.configuration, config);
        let right = find(&shell, "Recents (selected)");
        assert_eq!((right.0.left, right.0.right), (317, 465));
        assert_ne!(old, right.1);
        assert!(shell.update(AppEvent::Action(old)).is_empty());
        let rtl_next = find(&shell, "Next results").0;
        assert_eq!((rtl_next.left, rtl_next.right, rtl_next.top, rtl_next.bottom),
            (12, 240, next.top, next.bottom));
        assert!(home_target(&shell, "Previous results").is_none());

        assert!(shell.update(AppEvent::HostLayoutDirection(Some(RightToLeft))).is_empty());
        assert_eq!(find(&shell, "Recents (selected)"), right);
        click(&mut shell, "Next results");
        let last = "Recent 1 · Select again: File 1";
        let last_row = find(&shell, last);
        let rtl_prev = find(&shell, "Previous results").0;
        assert_eq!((rtl_prev.left, rtl_prev.right), (240, 467));
        assert!(home_target(&shell, "Next results").is_none());

        assert!(!shell.update(AppEvent::HostLayoutDirection(Some(LeftToRight))).is_empty());
        let ltr_prev = find(&shell, "Previous results").0;
        assert_eq!((ltr_prev.left, ltr_prev.right), (12, 239));
        assert_eq!(find(&shell, last).0, last_row.0); // no page/content reset
        let current = find(&shell, "Recents (selected)");
        assert!(shell.update(AppEvent::HostLayoutDirection(None)).is_empty());
        assert_eq!(shell.host_direction, None); // withdrawal, not observed LTR
        assert_eq!(find(&shell, "Recents (selected)"), current);

        assert!(!shell.update(AppEvent::HostLayoutDirection(Some(RightToLeft))).is_empty());
        assert!(!shell.update(AppEvent::HostLayoutDirection(None)).is_empty());
        assert_eq!(find(&shell, "Recents (selected)").0, left);
        click(&mut shell, "Previous results");
        assert!(home_target(&shell, last).is_none());
        assert!(!shell.update(AppEvent::HostLayoutDirection(Some(RightToLeft))).is_empty());
        shell.update(AppEvent::Closed);
        assert_eq!(shell.host_direction, None);
        shell.update(AppEvent::Opened(viewport));
        assert_eq!(find(&shell, "Recents (selected)").0, left);
    }

    #[test]
    fn home_font_reflows_on_either_startup_order_but_keeps_capped_actions() {
        let guide = "Open Office guide example";
        let large = WindowConfiguration::new(1.0, 2.0, None);
        for config_first in [true, false] {
            let mut shell = Shell::default();
            if config_first { shell.update(AppEvent::WindowConfiguration(large)); }
            shell.update(AppEvent::Opened(WindowMetrics::new(480, 960)));
            if !config_first {
                let (rect, id) = home_target(&shell, guide).unwrap();
                assert_eq!(rect, IRect::new(12, 48, 468, 96));
                assert!(!shell.update(AppEvent::WindowConfiguration(large)).is_empty());
                assert!(shell.update(AppEvent::Action(id)).is_empty());
            }
            let tall = home_target(&shell, guide).unwrap();
            assert_eq!(tall.0, IRect::new(12, 66, 468, 132));
            assert!(shell.update(AppEvent::WindowConfiguration(
                WindowConfiguration::new(1.0, 2.0, Some(true)))).is_empty());
            assert_eq!(home_target(&shell, guide), Some(tall));
            shell.update(AppEvent::Resized(WindowMetrics::new(480, 280)));
            let capped = home_target(&shell, guide).unwrap();
            assert_eq!(capped.0, IRect::new(12, 40, 468, 80));
            assert!(shell.update(AppEvent::WindowConfiguration(None)).is_empty());
            assert_eq!(home_target(&shell, guide), Some(capped));
            shell.update(AppEvent::WindowConfiguration(WindowConfiguration::new(2.0, 1.0, None)));
            assert_ne!(home_target(&shell, guide).unwrap().1, capped.1);
            assert!(shell.update(AppEvent::Action(capped.1)).is_empty());
        }
    }

    #[test]
    fn home_font_round_trip_keeps_the_result_anchor_and_retires_hidden_targets() {
        let mut shell = shell_with_picker();
        for i in 1..=40 {
            let uri = ContentUri::parse(&format!("content://test/document/{i}")).unwrap();
            shell.home.record_session_open(uri, Some(format!("File {i}")), "Unnamed");
        }
        let first = "Recent 18 · Select again: File 18"; // item 24 incl guide and heading
        let last = "Recent 7 · Select again: File 7";
        shell.update(AppEvent::Opened(WindowMetrics::new(480, 732)));
        click(&mut shell, "Next results");
        click(&mut shell, "Next results");
        let first_rect = home_target(&shell, first).unwrap().0;
        assert_eq!(first_rect, IRect::new(12, 48, 468, 96));
        let old = home_target(&shell, last).unwrap().1;
        shell.update(AppEvent::WindowConfiguration(WindowConfiguration::new(1.0, 2.0, None)));
        // 7 items per page instead of 12; starts at item 21, still contains 24.
        assert_eq!(home_target(&shell, first).unwrap().0, IRect::new(12, 264, 468, 330));
        assert!(home_target(&shell, last).is_none());
        assert!(shell.reduce(AppEvent::Action(old), |_| panic!("retired row launched picker")).is_empty());
        let (prev, _) = home_target(&shell, "Previous results").unwrap();
        let (next, _) = home_target(&shell, "Next results").unwrap();
        assert_eq!((prev.top, next.top, prev.bottom, next.bottom), (528, 528, 594, 594));
        assert!(prev.right <= next.left);
        // These transitions retire the scene, but not the Recents cursor.
        click(&mut shell, "Settings");
        assert!(matches!(shell.route, Route::NeedsHost { effect: HomeEffect::Settings, .. }));
        click(&mut shell, "Back to Home");
        let large_rect = IRect::new(12, 264, 468, 330);
        assert_eq!(home_target(&shell, first).unwrap().0, large_rect);
        click(&mut shell, "Library");
        click(&mut shell, "Recents");
        assert_eq!(home_target(&shell, first).unwrap().0, large_rect);
        shell.update(AppEvent::WindowConfiguration(None));
        assert_eq!(home_target(&shell, first).unwrap().0, first_rect);
        assert_ne!(home_target(&shell, last).unwrap().1, old);
        click(&mut shell, "Next results");
        assert!(home_target(&shell, first).is_none());
        click(&mut shell, "Previous results");
        assert_eq!(home_target(&shell, first).unwrap().0, first_rect);
    }

    #[test]
    fn live_home_resize_keeps_file_previous_and_next_in_distinct_native_slots() {
        let mut shell = shell_with_picker();
        for i in 1..=23 {
            let uri = ContentUri::parse(&format!("content://test/document/{i}")).unwrap();
            shell.home.record_session_open(uri, Some(format!("File {i}")), "Unnamed");
        }
        shell.update(AppEvent::Opened(WindowMetrics::new(480, 336)));
        for _ in 0..5 { click(&mut shell, "Next results"); } // first logical item 20
        let shape = |s: &Shell, both| s.with_node(ReaderPalette::Inherit, |root| {
            let Content::Frame { children: groups } = root.content else { panic!("Home") };
            let Content::Frame { children } = groups[0].content else { panic!("upper") };
            let (pager, items) = children.split_last().unwrap();
            let Content::Frame { children: slots } = pager.content else { panic!("pager is not a group") };
            assert_eq!(slots.len(), 2);
            assert!(matches!(slots[0].content, Content::Button { label: "Previous results", enabled: true, .. }));
            if both {
                assert!(matches!(slots[1].content, Content::Button { label: "Next results", enabled: true, .. }));
            } else {
                assert_eq!(slots[1].bounds, IRect::new(0, 0, 0, 0));
                assert!(matches!(slots[1].content, Content::Frame { children: [] }));
                assert!(matches!(items.last().unwrap().content,
                    Content::Button { label: "Recent 1 · Select again: File 1", .. }));
            }
            (items.len(), pager.bounds)
        }).unwrap();
        let (old_items, band) = shape(&shell, true);
        assert_eq!(band, IRect::new(12, 240, 468, 288));
        let prev = home_target(&shell, "Previous results").unwrap().1;
        let next = home_target(&shell, "Next results").unwrap().1;
        shell.update(AppEvent::Resized(WindowMetrics::new(480, 396)));
        // Same model and logical anchor. A new file occupies the old pager's pixels,
        // but now its parent slot used to be a Frame, not a file/arrow Button.
        assert_eq!(shape(&shell, false), (old_items + 1, IRect::new(12, 288, 468, 336)));
        assert_eq!(home_target(&shell, "Recent 1 · Select again: File 1").unwrap().0, band);
        for old in [prev, next] {
            assert!(shell.reduce(AppEvent::Action(old), |_| panic!("retired pager launched picker")).is_empty());
        }
        click(&mut shell, "Previous results");
        assert!(home_target(&shell, "Recent 1 · Select again: File 1").is_none());
    }

    #[test]
    fn reader_uses_resource_density_across_viewports_and_at_constant_size() {
        let mut shell = Shell::default();
        shell.update(AppEvent::Opened(WindowMetrics::new(480, 960)));
        click(&mut shell, "Open Office guide example");
        let back_height = |s: &Shell| s.with_node(ReaderPalette::Inherit, |root| {
            assert_eq!(root.background, None);
            let Content::Frame { children } = root.content else { panic!("reader frame") };
            children[0].bounds.bottom - children[0].bounds.top
        }).unwrap();
        assert_eq!(back_height(&shell), 56);
        let sampled = AppEvent::WindowConfiguration(WindowConfiguration::new(1.5, 1.0, Some(true)));
        assert!(!shell.update(sampled).is_empty());
        assert_eq!(back_height(&shell), 84);
        assert!(shell.update(sampled).is_empty());
        shell.update(AppEvent::Resized(WindowMetrics::new(1600, 800)));
        assert_eq!(back_height(&shell), 84);
        shell.update(AppEvent::WindowConfiguration(None));
        assert_eq!(back_height(&shell), 56);
    }

    #[test]
    fn font_only_change_reflows_the_current_external_slice_not_the_route() {
        let mut shell = Shell::default();
        shell.update(AppEvent::Opened(WindowMetrics::new(360, 640)));
        let bytes = format!(r"{{\rtf1 {}tail}}", r"\u26085?word ".repeat(1000));
        let doc = document::read_external(bytes.as_bytes(), &mut || false).unwrap();
        shell.route = Route::Reader(reading_scene::Reader::from_external(doc));
        let scene = |s: &Shell| s.with_node(ReaderPalette::Inherit, |root| {
            let Content::Frame { children } = root.content else { panic!("reader frame") };
            let text = reading_scene::test_body_value(&children[3], true);
            assert!(text.contains('日'));
            (text.as_ptr(), text.len(), children[3].bounds)
        }).unwrap();
        let configure = |s: &mut Shell, font| s.update(AppEvent::WindowConfiguration(
            WindowConfiguration::new(1.0, font, Some(false))));
        configure(&mut shell, 1.0);
        let first = scene(&shell);
        click(&mut shell, "Next text");
        let normal = scene(&shell);
        assert_ne!(first.0, normal.0);
        assert!(!configure(&mut shell, 2.0).is_empty());
        let larger = scene(&shell);
        assert_eq!(larger.2, normal.2); // dp geometry did not scale with the font
        assert!(larger.1 < normal.1 && larger.1 > 0);
        assert!((larger.0.addr()..larger.0.addr() + larger.1).contains(&normal.0.addr()));
        configure(&mut shell, 1.0);
        assert_eq!(scene(&shell), normal);
    }
}
