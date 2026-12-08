//! The Java result and callback belong to one database request in this window.
use super::{Editor, callbacks, close_owned, mailbox};
use crate::library::{Page, PageQuery, Sort};
use jni::{Env, JValue, errors::Error, jni_sig, jni_str,
    objects::{JClass, JClassLoader, JObject, JString}, refs::{Global, IntoAuto, LoaderContext, Reference}, vm::JavaVM};

pub(super) fn check(env: &mut Env<'_>, loader: &JClassLoader<'_>, window: &JClass<'_>) -> Result<(), Error> {
    env.get_method_id(window, jni_str!("readLibraryPage"),
        jni_sig!("(Ljava/lang/String;Ljava/lang/String;IIILjava/util/function/IntPredicate;)Lapp/smallthingz/alldoc/ui/LibraryPageRead;"))?;
    let class = LoaderContext::Loader(loader).load_class(env, jni_str!("app.smallthingz.alldoc.ui.LibraryPageRead"), true)?;
    env.get_method_id(&class, jni_str!("generation"), jni_sig!("()J"))?;
    env.get_method_id(&class, jni_str!("label"), jni_sig!("(I)Ljava/lang/String;"))?;
    env.get_method_id(&class, jni_str!("close"), jni_sig!("()V"))?;
    Ok(())
}

pub(crate) struct PageRead {
    vm: JavaVM,
    binding: Global<JObject<'static>>,
    callbacks: callbacks::Callbacks,
    inbox: mailbox::Inbox<i32>,
    limit: usize,
}

impl Editor {
    pub(crate) fn library_page(&self, key: &PageQuery, notify: impl Fn() -> bool + Send + Sync + 'static)
        -> Result<Option<PageRead>, Error> {
        let Some(window) = self.0.upgrade() else { return Ok(None); };
        if !(1..=48).contains(&key.limit) || key.offset > 1_000_000 { return Ok(None); }
        let (inbox, publisher) = mailbox::Inbox::new();
        let current = publisher.clone();
        window.vm.with_local_frame(10, |env| {
            let callbacks = window.callbacks.values(env, window.vm.clone(), -1..=key.limit as i32 + 1,
                move || current.current(), move |value| publisher.publish(value, &notify))?;
            let query = env.new_string(&key.text)?;
            let sort = env.new_string(match key.sort {
                Sort::Type => "TYPE", Sort::NameAsc => "NAME_ASC", Sort::NameDesc => "NAME_DESC",
                Sort::ModifiedDesc => "MODIFIED_DESC",
            })?;
            let local = env.call_method(window.object.as_obj(), jni_str!("readLibraryPage"),
                jni_sig!("(Ljava/lang/String;Ljava/lang/String;IIILjava/util/function/IntPredicate;)Lapp/smallthingz/alldoc/ui/LibraryPageRead;"),
                &[JValue::Object(&query), JValue::Object(&sort), JValue::Int(i32::from(key.hidden)),
                  JValue::Int(key.offset as i32), JValue::Int(key.limit as i32), JValue::Object(callbacks.object())])?.l()?;
            if local.is_null() { return Ok(None); }
            let binding = match env.new_global_ref(&local) {
                Ok(binding) => binding,
                Err(error) => { callbacks.retire(); let _ = close_owned(env, &local); return Err(error); }
            };
            Ok(Some(PageRead { vm: window.vm.clone(), binding, callbacks, inbox, limit: key.limit }))
        })
    }
}

impl PageRead {
    pub(crate) fn take(&self) -> Option<Result<Page, ()>> {
        let count = self.inbox.take()?;
        if count < 0 { return Some(Err(())); }
        let count = count as usize;
        Some(self.vm.with_local_frame(8, |env| -> Result<_, Error> {
            let generation = env.call_method(&self.binding, jni_str!("generation"), jni_sig!("()J"), &[])?.j()?;
            let mut labels = Vec::with_capacity(count.min(self.limit));
            for index in 0..count.min(self.limit) {
                let value = env.call_method(&self.binding, jni_str!("label"), jni_sig!("(I)Ljava/lang/String;"),
                    &[JValue::Int(index as i32)])?.l()?;
                let label = JString::cast_local(env, value)?.auto();
                labels.push(label.try_to_string(env)?);
            }
            Ok(Page { generation, labels, more: count > self.limit })
        }).map_err(|_| ()))
    }
}

impl Drop for PageRead {
    fn drop(&mut self) {
        self.inbox.retire();
        self.callbacks.retire();
        let _ = self.vm.with_local_frame(4, |env| close_owned(env, self.binding.as_obj()));
    }
}
