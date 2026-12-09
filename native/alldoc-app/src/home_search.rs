use crate::{Route, Shell, library::{HomeAction, HomeEffect, Tab}, managed_editor::{LibrarySearch, SearchChange}};
use native_ui::dsl::ActionId;

impl Shell {
    pub(super) fn current_search(&self) -> Option<&LibrarySearch> {
        let Route::Home(scene) = &self.route else { return None; };
        let field = self.library_search.as_ref()?;
        (self.home.owns(scene) && scene.search_bounds(field.action).is_some()).then_some(field)
    }

    pub(super) fn start_search(&mut self, tab: Tab, action: ActionId, value: String) {
        self.library_search = self.editor.as_ref().and_then(|(owner, wake)| {
            let wake = wake.clone();
            owner.open_search(action, &value, tab == Tab::Folders, move || wake.wake().is_ok()).ok().flatten()
        });
        if self.library_search.is_some() { self.show_home(); }
        else { self.route = Route::NeedsHost(HomeEffect::EditSearch { tab, editor: action, value }); }
    }

    pub(super) fn search_control(&mut self, action: ActionId) -> bool {
        let Route::Home(scene) = &self.route else { return false; };
        if !self.home.owns(scene) { return false; }
        let Some((editor, command)) = scene.search_control(action) else { return false; };
        match command {
            HomeAction::CloseSearch if self.current_search().is_some() => {
                // Retire this activation only. Keep any actual edit queued ahead of Close.
                self.take_search_text();
                self.library_search = None;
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

    pub(super) fn observe_search_editing(&mut self, editor: ActionId, editing: bool) -> bool {
        self.library_search.as_mut().filter(|f| f.action == editor).is_some_and(|f| f.editing.set(editing))
    }

    pub(super) fn apply_search_change(&mut self, editor: ActionId, change: Result<SearchChange, jni::errors::Error>) -> bool {
        match change {
            Ok(SearchChange::Query { text, editing }) => {
                let changed = self.observe_search_editing(editor, editing);
                self.home.commit_search(editor, text) || changed
            }
            Ok(SearchChange::Dismiss(text)) => {
                self.home.commit_search(editor, text);
                self.library_search = None;
                true
            }
            Ok(SearchChange::Retired) | Err(_) => { self.library_search = None; true }
        }
    }
}
