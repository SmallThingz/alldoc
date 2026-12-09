//! One inline search control. The receiving Window and its result registration outlive redraws.
use super::{Editor, callbacks, close_owned, mailbox};
use jni::{Env, JValue, errors::Error, jni_sig, jni_str, objects::{JClass, JClassLoader, JObject, JString},
    refs::{Global, LoaderContext, Reference}, vm::JavaVM};
use native_ui::{IRect, dsl::ActionId};
use crate::library::SearchEditing;

pub(super) fn check(env: &mut Env<'_>, loader: &JClassLoader<'_>, window: &JClass<'_>) -> Result<(), Error> {
    env.get_method_id(window, jni_str!("openLibrarySearch"),
        jni_sig!("(Ljava/lang/String;ZZLjava/util/function/IntPredicate;)Lapp/smallthingz/alldoc/ui/WindowLibrarySearch;"))?;
    let class = LoaderContext::Loader(loader).load_class(env, jni_str!("app.smallthingz.alldoc.ui.WindowLibrarySearch"), true)?;
    env.get_method_id(&class, jni_str!("preferredHeight"), jni_sig!("(IIZ)I"))?;
    env.get_method_id(&class, jni_str!("place"), jni_sig!("(IIII)Z"))?;
    env.get_method_id(&class, jni_str!("takeEditingChanges"), jni_sig!("()I"))?;
    env.get_method_id(&class, jni_str!("query"), jni_sig!("()Ljava/lang/String;"))?;
    env.get_method_id(&class, jni_str!("clearAndFocus"), jni_sig!("()V"))?;
    env.get_method_id(&class, jni_str!("dismissEditing"), jni_sig!("(Z)V"))?;
    env.get_method_id(&class, jni_str!("clearWithoutFocus"), jni_sig!("()Z"))?;
    env.get_method_id(&class, jni_str!("close"), jni_sig!("()V"))?;
    Ok(())
}

use crate::managed_editor::DismissSearch;

pub(crate) enum SearchChange { Query { text: String, editing: bool, text_changed: bool, escaped: bool }, Retired }

pub(crate) struct LibrarySearch {
    pub(crate) action: ActionId,
    pub(crate) editing: SearchEditing,
    inbox: mailbox::Inbox<i32>,
    callbacks: callbacks::Callbacks,
    vm: JavaVM,
    binding: Global<JObject<'static>>,
}

impl Editor {
    pub(crate) fn open_search(&self, action: ActionId, value: &str, folder: bool, focus: bool,
        notify: impl Fn() -> bool + Send + Sync + 'static) -> Result<Option<LibrarySearch>, Error> {
        let Some(window) = self.0.upgrade() else { return Ok(None); };
        let (inbox, publisher) = mailbox::Inbox::new();
        let current = publisher.clone();
        window.vm.with_local_frame(8, |env| {
            let callbacks = window.callbacks.values(env, window.vm.clone(), 0..=1, move || current.current(),
                move |value| publisher.publish(value, &notify))?;
            let value = env.new_string(value)?;
            let local = env.call_method(window.object.as_obj(), jni_str!("openLibrarySearch"),
                jni_sig!("(Ljava/lang/String;ZZLjava/util/function/IntPredicate;)Lapp/smallthingz/alldoc/ui/WindowLibrarySearch;"),
                &[JValue::Object(&value), JValue::Bool(folder.into()), JValue::Bool(focus.into()),
                    JValue::Object(callbacks.object())])?.l()?;
            if local.is_null() { return Ok(None); }
            let binding = match env.new_global_ref(&local) {
                Ok(binding) => binding,
                Err(error) => { callbacks.retire(); let _ = close_owned(env, &local); return Err(error); }
            };
            Ok(Some(LibrarySearch { action, editing: SearchEditing::default(), inbox, callbacks, binding, vm: window.vm.clone() }))
        })
    }
}

impl LibrarySearch {
    pub(crate) fn preferred_height(&self, width: i32, limit: i32, rtl: bool) -> Option<i32> {
        self.vm.with_local_frame(4, |env| env.call_method(&self.binding,
            jni_str!("preferredHeight"), jni_sig!("(IIZ)I"),
            &[JValue::Int(width), JValue::Int(limit), JValue::Bool(rtl.into())])?.i()).ok().filter(|&h| h > 0)
    }

    pub(crate) fn place(&self, r: IRect) -> Result<bool, Error> {
        self.vm.with_local_frame(4, |env| env.call_method(&self.binding, jni_str!("place"), jni_sig!("(IIII)Z"),
            &[JValue::Int(r.left), JValue::Int(r.top), JValue::Int(r.right), JValue::Int(r.bottom)])?.z())
    }

    pub(crate) fn dismiss_editing(&mut self, cause: DismissSearch) -> Result<(), Error> {
        let (back, return_focus) = match cause {
            DismissSearch::Back(owner) => (Some(owner), true),
            DismissSearch::Close => (None, true),
            DismissSearch::Menu => (None, false),
        };
        if !self.editing.begin_dismissal(back) { return Ok(()); }
        self.vm.with_local_frame(4, |env| env.call_method(&self.binding,
            jni_str!("dismissEditing"), jni_sig!("(Z)V"), &[JValue::Bool(return_focus.into())])?.v())?;
        Ok(())
    }

    pub(crate) fn clear_without_focus(&self) -> Result<bool, Error> {
        self.vm.with_local_frame(4, |env| env.call_method(&self.binding,
            jni_str!("clearWithoutFocus"), jni_sig!("()Z"), &[])?.z())
    }

    pub(crate) fn clear_and_focus(&self) -> Result<(), Error> {
        self.vm.with_local_frame(4, |env| env.call_method(&self.binding, jni_str!("clearAndFocus"), jni_sig!("()V"), &[])?.v())
    }

    /// A span-only selection/composition change never replaces the live Editable.
    pub(crate) fn take(&self) -> Option<Result<SearchChange, Error>> {
        if !self.callbacks.current() { return Some(Ok(SearchChange::Retired)); }
        if self.inbox.take()? == 0 { return Some(Ok(SearchChange::Retired)); }
        Some(self.vm.with_local_frame(4, |env| {
            let text = env.call_method(&self.binding, jni_str!("query"), jni_sig!("()Ljava/lang/String;"), &[])?.l()?;
            if text.is_null() { return Ok(SearchChange::Retired); }
            let value = JString::cast_local(env, text)?.try_to_string(env)?;
            let state = env.call_method(&self.binding, jni_str!("takeEditingChanges"), jni_sig!("()I"), &[])?.i()?;
            if !(0..=7).contains(&state) { return Ok(SearchChange::Retired); }
            Ok(SearchChange::Query { text: value, editing: state & 1 != 0, text_changed: state & 2 != 0, escaped: state & 4 != 0 })
        }))
    }
}

impl Drop for LibrarySearch {
    fn drop(&mut self) {
        self.inbox.retire();
        self.callbacks.retire();
        let _ = self.vm.with_local_frame(4, |env| close_owned(env, self.binding.as_obj()));
    }
}
