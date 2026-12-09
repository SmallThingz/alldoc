use crate::{Route, Shell, library::{HomeAction, HomeEffect, Tab}, managed_editor::{DismissSearch, LibrarySearch, SearchChange}};
use native_ui::dsl::ActionId;

impl Shell {
    pub(super) fn current_search(&self) -> Option<&LibrarySearch> {
        let Route::Home(scene) = &self.route else { return None; };
        let field = self.library_search.as_ref()?;
        (self.home.owns(scene) && scene.search_bounds(field.action).is_some()).then_some(field)
    }

    fn search_binding(&self, tab: Tab, action: ActionId, value: &str, focus: bool) -> Option<LibrarySearch> {
        let (owner, wake) = self.editor.as_ref()?;
        let wake = wake.clone();
        owner.open_search(action, value, tab == Tab::Folders, focus, move || wake.wake().is_ok()).ok().flatten()
    }

    pub(super) fn prepare_idle_search(&mut self) {
        let previous = match &self.route { Route::Home(scene) => Some(scene), _ => None };
        if let Some((tab, action, value)) = self.home.entering_search(previous) {
            // Save the departing field's selection before Kotlin begins the next visit.
            self.library_search = None;
            self.library_search = self.search_binding(tab, action, value, false);
        }
    }

    pub(super) fn start_search(&mut self, tab: Tab, action: ActionId, value: String) {
        self.library_search = self.search_binding(tab, action, &value, true);
        if self.library_search.is_some() { self.show_home(); }
        else { self.route = Route::needs_host(HomeEffect::EditSearch { tab, editor: action, value }); }
    }

    pub(super) fn search_control(&mut self, action: ActionId) -> bool {
        let Route::Home(scene) = &self.route else { return false; };
        if !self.home.owns(scene) { return false; }
        let Some((editor, command)) = scene.search_control(action) else { return false; };
        match command {
            HomeAction::CloseSearch if self.current_search().is_some() => {
                if let Some(field) = &mut self.library_search && field.dismiss_editing(DismissSearch::Close).is_err() {
                    self.library_search = None;
                }
            }
            HomeAction::SetQuery(value) if value.is_empty() => {
                if let Some(field) = self.current_search() {
                    if field.clear_and_focus().is_err() { self.library_search = None; }
                }
                self.home.commit_search(editor, String::new());
                if self.library_search.is_none() {
                    if let Some(HomeEffect::EditSearch { tab, editor, value }) = self.home.reduce(HomeAction::EditSearch) {
                        self.start_search(tab, editor, value);
                    }
                    return true;
                }
            }
            _ => return false,
        }
        self.show_home();
        true
    }

    pub(super) fn poll_search(&self) -> Option<(ActionId, Result<SearchChange, jni::errors::Error>)> {
        let field = self.current_search()?;
        Some((field.action, field.take()?))
    }

    pub(super) fn take_search_text(&mut self) -> bool {
        let Some((editor, change)) = self.poll_search() else { return false; };
        self.apply_search_change(editor, change)
    }

    pub(super) fn observe_search_editing(&mut self, editor: ActionId, editing: bool, escaped: bool) -> bool {
        self.library_search.as_mut().filter(|f| f.action == editor).is_some_and(|f| f.editing.observe(editing, escaped))
    }

    pub(super) fn apply_search_change(&mut self, editor: ActionId, change: Result<SearchChange, jni::errors::Error>) -> bool {
        match change {
            Ok(SearchChange::Query { text, editing, text_changed, escaped }) => {
                let changed = self.observe_search_editing(editor, editing, escaped);
                self.home.commit_search(editor, text) || changed || text_changed
            }
            Ok(SearchChange::Retired) | Err(_) => { self.library_search = None; true }
        }
    }
}
